/*
 * Comprehensive host C11 test suite for oronix-api CLI & all 24 termux-* compat
 * applets using a live in-process threaded AF_UNIX SOCK_SEQPACKET + SCM_RIGHTS
 * mock server.
 */
#define _POSIX_C_SOURCE 200809L

#include "api_client.h"
#include "jx_vapi_proto.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

static int g_passed = 0;
static char g_self_exe[4096];

static void check(bool cond, const char *msg) {
    if (!cond) {
        fprintf(stderr, "FAIL: %s\n", msg);
        exit(1);
    }
    g_passed++;
}

/* ======================== MOCK SEQPACKET + SCM_RIGHTS SERVER ======================== */

struct mock_server {
    int listen_fd;
    volatile int stop;
    char tmp_dir[256];
    char mock_photo_path[320];
    uint8_t expected_photo[8192];
    size_t expected_photo_len;

    pthread_mutex_t mu;
    char last_method[64];
    char last_params[4096];
    uint32_t last_flags;
    uint32_t last_req_id;
    int req_count;
    int cancel_count;
    uint32_t last_cancel_req_id;
    uint8_t received_share[4096];
    size_t received_share_len;
    bool received_share_had_fd;
    int force_mode; /* 0=normal, 1=bad_magic, 2=hang_until_cancel, 3=err_policy, 4=err_errno, 5=eof_early */
};

static int srv_send_pkt(
        int cfd,
        uint16_t msg_type,
        uint32_t flags,
        uint32_t req_id,
        int32_t err,
        const char *payload,
        int fd_to_send,
        uint32_t magic_override) {
    size_t plen = payload ? strlen(payload) : 0U;
    struct vapi_msg_hdr hdr;
    memset(&hdr, 0, sizeof(hdr));
    hdr.magic = magic_override ? magic_override : VAPI_MAGIC;
    hdr.version = VAPI_PROTO_VER;
    hdr.msg_type = msg_type;
    hdr.flags = flags;
    hdr.req_id = req_id;
    hdr.err = err;
    hdr.payload_len = (uint32_t)plen;

    struct iovec iov[2];
    iov[0].iov_base = &hdr;
    iov[0].iov_len = sizeof(hdr);
    iov[1].iov_base = (void *)payload;
    iov[1].iov_len = plen;

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = iov;
    msg.msg_iovlen = plen > 0U ? 2 : 1;

    union {
        char buf[CMSG_SPACE(sizeof(int))];
        struct cmsghdr align;
    } cmsg_u;
    memset(&cmsg_u, 0, sizeof(cmsg_u));

    if (fd_to_send >= 0) {
        msg.msg_control = cmsg_u.buf;
        msg.msg_controllen = CMSG_SPACE(sizeof(int));
        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cmsg), &fd_to_send, sizeof(int));
    }

    ssize_t sent = sendmsg(cfd, &msg, MSG_NOSIGNAL);
    return sent == (ssize_t)(sizeof(hdr) + plen) ? 0 : -1;
}

static bool srv_wait_cancel(int cfd, struct mock_server *srv, int wait_ms, uint32_t expect_req_id) {
    struct pollfd pfd;
    pfd.fd = cfd;
    pfd.events = POLLIN;
    pfd.revents = 0;
    int prc = poll(&pfd, 1, wait_ms);
    if (prc <= 0) return false;
    struct vapi_msg_hdr chdr;
    ssize_t n = recv(cfd, &chdr, sizeof(chdr), MSG_DONTWAIT);
    if (n == (ssize_t)sizeof(chdr) &&
        chdr.magic == VAPI_MAGIC &&
        chdr.msg_type == VAPI_MSG_CANCEL &&
        chdr.req_id == expect_req_id) {
        pthread_mutex_lock(&srv->mu);
        srv->cancel_count++;
        srv->last_cancel_req_id = chdr.req_id;
        pthread_mutex_unlock(&srv->mu);
        return true;
    }
    return false;
}

static void handle_mock_conn(struct mock_server *srv, int cfd) {
    size_t rx_cap = sizeof(struct vapi_msg_hdr) + VAPI_MAX_PAYLOAD_LEN + 1U;
    uint8_t *rx = (uint8_t *)malloc(rx_cap);
    if (!rx) return;

    union {
        char buf[CMSG_SPACE(sizeof(int) * 4)];
        struct cmsghdr align;
    } cmsg_u;
    memset(&cmsg_u, 0, sizeof(cmsg_u));

    struct iovec iov;
    iov.iov_base = rx;
    iov.iov_len = sizeof(struct vapi_msg_hdr) + VAPI_MAX_PAYLOAD_LEN;

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_u.buf;
    msg.msg_controllen = sizeof(cmsg_u.buf);

    ssize_t n = recvmsg(cfd, &msg, MSG_CMSG_CLOEXEC);
    int recv_fd = -1;
    for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
         cmsg != NULL;
         cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
            size_t dlen = cmsg->cmsg_len > CMSG_LEN(0)
                ? (size_t)(cmsg->cmsg_len - CMSG_LEN(0)) : 0U;
            size_t cnt = dlen / sizeof(int);
            for (size_t i = 0; i < cnt; i++) {
                int fd = -1;
                memcpy(&fd, CMSG_DATA(cmsg) + (i * sizeof(int)), sizeof(int));
                if (fd >= 0) {
                    if (recv_fd < 0) recv_fd = fd;
                    else close(fd);
                }
            }
        }
    }

    if (n < (ssize_t)sizeof(struct vapi_msg_hdr)) {
        if (recv_fd >= 0) close(recv_fd);
        free(rx);
        return;
    }

    struct vapi_msg_hdr hdr;
    memcpy(&hdr, rx, sizeof(hdr));
    if (hdr.magic != VAPI_MAGIC || hdr.version != VAPI_PROTO_VER ||
        hdr.msg_type != VAPI_MSG_REQ ||
        (size_t)n != sizeof(hdr) + (size_t)hdr.payload_len) {
        if (recv_fd >= 0) close(recv_fd);
        free(rx);
        return;
    }

    char *payload = (char *)(rx + sizeof(hdr));
    payload[hdr.payload_len] = '\0';

    char method[64] = {0};
    (void)api_json_get_string(payload, hdr.payload_len, "method", method, sizeof(method), NULL);

    struct api_json_val params_val;
    bool has_params = api_json_find_field(payload, hdr.payload_len, "params", &params_val);

    pthread_mutex_lock(&srv->mu);
    int mode = srv->force_mode;
    srv->req_count++;
    srv->last_flags = hdr.flags;
    srv->last_req_id = hdr.req_id;
    snprintf(srv->last_method, sizeof(srv->last_method), "%s", method);
    if (has_params) {
        size_t clen = params_val.len < sizeof(srv->last_params) - 1U
            ? params_val.len : sizeof(srv->last_params) - 1U;
        memcpy(srv->last_params, params_val.ptr, clen);
        srv->last_params[clen] = '\0';
    } else {
        srv->last_params[0] = '\0';
    }
    pthread_mutex_unlock(&srv->mu);

    if (mode == 1) {
        if (recv_fd >= 0) close(recv_fd);
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0, "{\"ok\":true}", -1, 0xDEADBEEFU);
        free(rx);
        return;
    }
    if (mode == 2) {
        if (recv_fd >= 0) close(recv_fd);
        /* Emit one event so client is actively polling, then wait for VAPI_MSG_CANCEL. */
        srv_send_pkt(cfd, VAPI_MSG_EVENT, VAPI_FLAG_ACTION_WAIT, hdr.req_id, 0,
            "{\"event_type\":2,\"data\":{\"action\":\"wait\"}}", -1, 0U);
        (void)srv_wait_cancel(cfd, srv, 3000, hdr.req_id);
        free(rx);
        return;
    }
    if (mode == 3) {
        if (recv_fd >= 0) close(recv_fd);
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":false,\"code\":2,\"error\":\"policy_denied\",\"message\":\"Camera domain is OFF\"}",
            -1, 0U);
        free(rx);
        return;
    }
    if (mode == 4) {
        if (recv_fd >= 0) close(recv_fd);
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, -EACCES, "", -1, 0U);
        free(rx);
        return;
    }
    if (mode == 5) {
        if (recv_fd >= 0) close(recv_fd);
        free(rx);
        return; /* Close immediately without sending VAPI_MSG_RESP */
    }

    if (strcmp(method, "system.status") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"ready\":true,\"protocol\":1}}", -1, 0U);
    } else if (strcmp(method, "system.caps") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"device\":\"allow\",\"ui\":\"ask\",\"camera\":\"allow\"}}",
            -1, 0U);
    } else if (strcmp(method, "device.info") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"manufacturer\":\"Oronix\",\"model\":\"TestPhone\",\"sdk\":35}}",
            -1, 0U);
    } else if (strcmp(method, "device.battery") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"health\":\"GOOD\",\"percentage\":88,\"plugged\":\"PLUGGED_USB\",\"status\":\"CHARGING\",\"temperature\":29.5}}",
            -1, 0U);
    } else if (strcmp(method, "device.brightness") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"brightness\":128,\"auto\":false}}", -1, 0U);
    } else if (strcmp(method, "device.volume") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":[{\"stream\":\"music\",\"volume\":8,\"max_volume\":15}]}",
            -1, 0U);
    } else if (strcmp(method, "device.vibrate") == 0 ||
               strcmp(method, "device.torch") == 0 ||
               strcmp(method, "device.tts") == 0 ||
               strcmp(method, "ui.toast") == 0 ||
               strcmp(method, "ui.notify.post") == 0 ||
               strcmp(method, "ui.notify.remove") == 0 ||
               strcmp(method, "ui.clipboard.set") == 0 ||
               strcmp(method, "ir.transmit") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{}}", -1, 0U);
    } else if (strcmp(method, "device.sensor.list") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"sensors\":[\"Accelerometer\",\"Gyroscope\"]}}",
            -1, 0U);
    } else if (strcmp(method, "device.sensor.stream") == 0) {
        /* Emit an ACTION_REQUIRED notice first (must be skipped in non-raw stdout!), then 5 samples. */
        srv_send_pkt(cfd, VAPI_MSG_EVENT, VAPI_FLAG_ACTION_WAIT, hdr.req_id, 0,
            "{\"event_type\":2,\"data\":{\"prompt\":\"allow sensor\"}}", -1, 0U);
        bool cancelled = false;
        for (int i = 1; i <= 5; i++) {
            char ev[128];
            snprintf(ev, sizeof(ev), "{\"event_type\":1,\"data\":{\"seq\":%d,\"values\":[0.1,0.2,9.8]}}", i);
            if (srv_send_pkt(cfd, VAPI_MSG_EVENT, 0U, hdr.req_id, 0, ev, -1, 0U) != 0) {
                break;
            }
            if (srv_wait_cancel(cfd, srv, 40, hdr.req_id)) {
                cancelled = true;
                break;
            }
        }
        if (!cancelled) {
            srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
                "{\"ok\":true,\"code\":0,\"data\":{}}", -1, 0U);
        }
    } else if (strcmp(method, "ui.notify.list") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"notifications\":[{\"id\":\"n1\",\"title\":\"Hi\"}],\"count\":1}}", -1, 0U);
    } else if (strcmp(method, "ui.dialog") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_EVENT, VAPI_FLAG_ACTION_WAIT, hdr.req_id, 0,
            "{\"event_type\":2,\"data\":{\"actionToken\":\"0123456789abcdef0123456789abcdef\"}}",
            -1, 0U);
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"code\":-1,\"text\":\"yes\"}}", -1, 0U);
    } else if (strcmp(method, "ui.share") == 0) {
        size_t total = 0U;
        uint8_t tmp[4096];
        bool had_fd = (recv_fd >= 0);
        if (recv_fd >= 0) {
            for (;;) {
                ssize_t r = read(recv_fd, tmp + total, sizeof(tmp) - total);
                if (r < 0 && errno == EINTR) continue;
                if (r <= 0) break;
                total += (size_t)r;
                if (total >= sizeof(tmp)) break;
            }
        }
        pthread_mutex_lock(&srv->mu);
        srv->received_share_had_fd = had_fd;
        srv->received_share_len = total;
        if (total > 0U) memcpy(srv->received_share, tmp, total);
        pthread_mutex_unlock(&srv->mu);

        char resp_json[128];
        snprintf(resp_json, sizeof(resp_json),
            "{\"ok\":true,\"code\":0,\"data\":{\"shared\":true,\"received_bytes\":%zu}}", total);
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0, resp_json, -1, 0U);
    } else if (strcmp(method, "ui.clipboard.get") == 0) {
        /* Test escaping + Unicode surrogate pair decoding! */
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"text\":\"Hello \\\"Oronix\\\"\\nLine2 \\uD83D\\uDE80\"}}",
            -1, 0U);
    } else if (strcmp(method, "ui.biometric") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"errors\":[],\"failed_attempts\":0,\"auth_result\":\"AUTH_RESULT_SUCCESS\"}}",
            -1, 0U);
    } else if (strcmp(method, "location.get") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"latitude\":35.6895,\"longitude\":139.6917,\"provider\":\"gps\"}}",
            -1, 0U);
    } else if (strcmp(method, "location.watch") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_EVENT, 0U, hdr.req_id, 0,
            "{\"event_type\":1,\"data\":{\"latitude\":35.6895,\"longitude\":139.6917,\"seq\":1}}", -1, 0U);
        if (!srv_wait_cancel(cfd, srv, 120, hdr.req_id)) {
            srv_send_pkt(cfd, VAPI_MSG_EVENT, 0U, hdr.req_id, 0,
                "{\"event_type\":1,\"data\":{\"latitude\":35.6900,\"longitude\":139.6920,\"seq\":2}}", -1, 0U);
            srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
                "{\"ok\":true,\"code\":0,\"data\":{}}", -1, 0U);
        }
    } else if (strcmp(method, "network.info") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"connected\":true,\"transports\":[\"wifi\"]}}", -1, 0U);
    } else if (strcmp(method, "wifi.info") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"ssid\":\"OronixNet\",\"rssi\":-45,\"ip\":\"192.168.1.42\"}}",
            -1, 0U);
    } else if (strcmp(method, "wifi.scan") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"results\":[{\"bssid\":\"aa:bb:cc:dd:ee:ff\",\"ssid\":\"OronixNet\",\"rssi\":-45}],\"count\":1}}",
            -1, 0U);
    } else if (strcmp(method, "camera.info") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"cameras\":[{\"id\":\"0\",\"facing\":\"back\"}],\"count\":1}}", -1, 0U);
    } else if (strcmp(method, "camera.photo") == 0) {
        int pfd = open(srv->mock_photo_path, O_RDONLY | O_CLOEXEC);
        if (pfd >= 0) {
            char resp_json[128];
            snprintf(resp_json, sizeof(resp_json),
                "{\"ok\":true,\"code\":0,\"data\":{\"bytes\":%zu,\"mime\":\"image/jpeg\"}}",
                srv->expected_photo_len);
            srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF | VAPI_FLAG_HAS_FD, hdr.req_id, 0,
                resp_json, pfd, 0U);
            close(pfd);
        } else {
            srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, -EIO,
                "{\"ok\":false,\"code\":14,\"error\":\"internal_error\",\"message\":\"mock photo missing\"}",
                -1, 0U);
        }
    } else if (strcmp(method, "bt.status") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"enabled\":true,\"name\":\"OronixPhone\"}}", -1, 0U);
    } else if (strcmp(method, "bt.scan") == 0) {
        if ((hdr.flags & VAPI_FLAG_STREAM) != 0U) {
            srv_send_pkt(cfd, VAPI_MSG_EVENT, 0U, hdr.req_id, 0,
                "{\"event_type\":1,\"data\":{\"address\":\"11:22:33:44:55:66\",\"rssi\":-60}}", -1, 0U);
            srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
                "{\"ok\":true,\"code\":0,\"data\":{}}", -1, 0U);
        } else {
            srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
                "{\"ok\":true,\"code\":0,\"data\":[{\"address\":\"11:22:33:44:55:66\",\"rssi\":-60}]}",
                -1, 0U);
        }
    } else if (strcmp(method, "nfc.status") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"supported\":true,\"enabled\":true}}", -1, 0U);
    } else if (strcmp(method, "ir.frequencies") == 0) {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, 0,
            "{\"ok\":true,\"code\":0,\"data\":{\"frequencies\":[{\"min\":30000,\"max\":60000}],\"count\":1}}", -1, 0U);
    } else {
        srv_send_pkt(cfd, VAPI_MSG_RESP, VAPI_FLAG_EOF, hdr.req_id, -ENOSYS,
            "{\"ok\":false,\"code\":6,\"error\":\"unknown_method\",\"message\":\"Unknown method\"}",
            -1, 0U);
    }

    if (recv_fd >= 0) close(recv_fd);
    free(rx);
}

static void *mock_server_thread(void *arg) {
    struct mock_server *srv = (struct mock_server *)arg;
    while (!srv->stop) {
        int cfd = accept(srv->listen_fd, NULL, NULL);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            break;
        }
        handle_mock_conn(srv, cfd);
        close(cfd);
    }
    return NULL;
}

/* ======================== ASYNC-SIGNAL-SAFE SUBPROCESS RUNNER ======================== */

struct proc_result {
    int exit_code;
    char out[16384];
    size_t out_len;
    char err[4096];
    size_t err_len;
};

static size_t read_all_fd(int fd, char *buf, size_t cap) {
    size_t pos = 0U;
    while (pos + 1U < cap) {
        ssize_t n = read(fd, buf + pos, cap - 1U - pos);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        pos += (size_t)n;
    }
    buf[pos] = '\0';
    return pos;
}

static struct proc_result run_exec_full(
        const char *exe_path,
        char *const argv[],
        const char *env_sock,
        const char *env_xdg,
        const char *stdin_data,
        size_t stdin_len,
        int send_signal_after_ms,
        int signal_num) {
    struct proc_result r;
    memset(&r, 0, sizeof(r));
    r.exit_code = -1;

    int in_pipe[2] = {-1, -1};
    int out_pipe[2] = {-1, -1};
    int err_pipe[2] = {-1, -1};
    check(pipe(in_pipe) == 0, "pipe stdin");
    check(pipe(out_pipe) == 0, "pipe stdout");
    check(pipe(err_pipe) == 0, "pipe stderr");

    /* Prepare envp in parent before fork() so child stays 100% async-signal-safe. */
    char sock_env[320];
    char xdg_env[320];
    char *envp[4];
    int ei = 0;
    envp[ei++] = "PATH=/usr/bin:/bin";
    if (env_sock) {
        int n = snprintf(sock_env, sizeof(sock_env), "ORONIX_API_SOCK=%s", env_sock);
        check(n > 0 && (size_t)n < sizeof(sock_env), "format sock_env");
        envp[ei++] = sock_env;
    }
    if (env_xdg) {
        int n = snprintf(xdg_env, sizeof(xdg_env), "ORONIX_XDG_OPEN=%s", env_xdg);
        check(n > 0 && (size_t)n < sizeof(xdg_env), "format xdg_env");
        envp[ei++] = xdg_env;
    }
    envp[ei] = NULL;

    pid_t pid = fork();
    check(pid >= 0, "fork");
    if (pid == 0) {
        close(in_pipe[1]);
        close(out_pipe[0]);
        close(err_pipe[0]);
        if (dup2(in_pipe[0], STDIN_FILENO) < 0) _exit(125);
        if (dup2(out_pipe[1], STDOUT_FILENO) < 0) _exit(125);
        if (dup2(err_pipe[1], STDERR_FILENO) < 0) _exit(125);
        close(in_pipe[0]);
        close(out_pipe[1]);
        close(err_pipe[1]);
        execve(exe_path, argv, envp);
        _exit(127);
    }

    close(in_pipe[0]);
    close(out_pipe[1]);
    close(err_pipe[1]);

    if (stdin_data && stdin_len > 0U) {
        check(api_write_all(in_pipe[1], stdin_data, stdin_len) == 0, "write child stdin");
    }
    close(in_pipe[1]);

    if (send_signal_after_ms > 0) {
        /* Poll briefly before signalling child so child has connected & entered poll(). */
        (void)poll(NULL, 0, send_signal_after_ms);
        (void)kill(pid, signal_num);
    }

    r.out_len = read_all_fd(out_pipe[0], r.out, sizeof(r.out));
    r.err_len = read_all_fd(err_pipe[0], r.err, sizeof(r.err));
    close(out_pipe[0]);
    close(err_pipe[0]);

    int status = 0;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    if (WIFEXITED(status)) {
        r.exit_code = WEXITSTATUS(status);
    } else if (WIFSIGNALED(status)) {
        r.exit_code = 128 + WTERMSIG(status);
    }
    return r;
}

static struct proc_result run_applet(
        const char *applet,
        char *const args[],
        const char *env_sock,
        const char *stdin_data) {
    char *argv[32];
    int idx = 0;
    argv[idx++] = g_self_exe;
    argv[idx++] = "--exec-applet";
    argv[idx++] = (char *)applet;
    if (args) {
        for (int i = 0; args[i] != NULL && idx < 31; i++) {
            argv[idx++] = args[i];
        }
    }
    argv[idx] = NULL;
    return run_exec_full(g_self_exe, argv, env_sock, NULL,
        stdin_data, stdin_data ? strlen(stdin_data) : 0U, 0, 0);
}

/* ======================== UNIT TESTS: PROTOCOL & JSON ======================== */

static void test_protocol_and_applets(void) {
    check(sizeof(struct vapi_msg_hdr) == 24U, "vapi_msg_hdr is exact 24B");
    check(VAPI_MAGIC == 0x41504931U && VAPI_PROTO_VER == 1U, "VAPI magic and version");
    check(oronix_api_client_proto_version() == 1, "client proto version == 1");
    check(k_oronix_termux_applet_count == 24U, "exact 24 termux compat applets");

    for (size_t i = 0; i < k_oronix_termux_applet_count; i++) {
        check(oronix_termux_is_compat_applet(k_oronix_termux_applets[i]) == 1,
            "registered compat applet recognized");
    }
    check(oronix_termux_is_compat_applet("termux-unknown") == 0, "unknown termux-* rejected");
    check(oronix_termux_is_compat_applet("oronix-api") == 0, "oronix-api is not termux compat");
    check(oronix_termux_is_compat_applet("") == 0, "empty applet rejected");
    check(oronix_termux_is_compat_applet(NULL) == 0, "NULL applet rejected");
}

static void test_json_builder_and_parser(void) {
    /* Builder escaping & nested structures */
    struct api_jbuf jb;
    api_jbuf_init(&jb, 1024U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str(&jb, "msg", "quote\"slash\\nl\ntab\tctrl\x01");
    api_jbuf_kv_int(&jb, "neg", -42);
    api_jbuf_key(&jb, "big");
    api_jbuf_uint(&jb, 123456789ULL);
    volatile double zero_d = 0.0;
    api_jbuf_kv_double(&jb, "pi", 3.25);
    api_jbuf_kv_double(&jb, "nan_v", zero_d / zero_d);
    api_jbuf_kv_bool(&jb, "ok", true);
    api_jbuf_kv_bool(&jb, "no", false);
    api_jbuf_kv_arr_begin(&jb, "arr");
    api_jbuf_str(&jb, "a");
    api_jbuf_int(&jb, 2);
    api_jbuf_null(&jb);
    api_jbuf_arr_end(&jb);
    api_jbuf_kv_obj_begin(&jb, "nested");
    api_jbuf_kv_int(&jb, "neg", 999); /* Must not shadow top-level "neg"! */
    api_jbuf_obj_end(&jb);
    api_jbuf_obj_end(&jb);

    check(api_jbuf_ok(&jb), "jbuf built cleanly");
    check(strstr(jb.buf, "\"msg\":\"quote\\\"slash\\\\nl\\ntab\\tctrl\\u0001\"") != NULL,
        "jbuf escaped quotes, slash, newline, tab, control char");
    check(strstr(jb.buf, "\"nan_v\":null") != NULL, "jbuf NaN -> null");
    check(strstr(jb.buf, "\"arr\":[\"a\",2,null]") != NULL, "jbuf array formatting");

    /* Parser extraction */
    bool bval = false;
    check(api_json_get_bool(jb.buf, jb.len, "ok", &bval) && bval, "extract bool true");
    check(api_json_get_bool(jb.buf, jb.len, "no", &bval) && !bval, "extract bool false");

    int64_t ival = 0;
    check(api_json_get_int64(jb.buf, jb.len, "neg", &ival) && ival == -42,
        "extract top-level int without nested shadowing");

    char sbuf[128];
    size_t slen = 0U;
    check(api_json_get_string(jb.buf, jb.len, "msg", sbuf, sizeof(sbuf), &slen),
        "extract escaped string");
    check(slen == strlen("quote\"slash\\nl\ntab\tctrl\x01") &&
          memcmp(sbuf, "quote\"slash\\nl\ntab\tctrl\x01", slen) == 0,
        "unescaped string matches original bytes");

    struct api_json_val arr_v;
    check(api_json_find_field(jb.buf, jb.len, "arr", &arr_v) &&
          arr_v.type == API_JSON_ARRAY &&
          arr_v.len == 12U && memcmp(arr_v.ptr, "[\"a\",2,null]", 12U) == 0,
        "extract raw JSON array slice");

    api_jbuf_free(&jb);

    /* Unicode + surrogate pair + escaped key */
    const char *ujson = "{\"k\\u0065y\":\"A\\u00E9\\u4E2D\\uD83D\\uDE80\"}";
    char *udup = api_json_dup_string(ujson, strlen(ujson), "key", &slen);
    check(udup != NULL, "escaped key matched and unicode string duped");
    /* A (1) + U+00E9 (C3 A9) + U+4E2D (E4 B8 AD) + U+1F680 (F0 9F 9A 80) = 10 bytes */
    const char want_utf8[] = "A\xC3\xA9\xE4\xB8\xAD\xF0\x9F\x9A\x80";
    check(slen == sizeof(want_utf8) - 1U && memcmp(udup, want_utf8, slen) == 0,
        "UTF-8 decoding of BMP & surrogate pairs");
    free(udup);

    /* Malformed JSON & overflow bounds */
    struct api_json_val dummy;
    check(!api_json_find_field("[1,2,3]", 7U, "a", &dummy), "array root rejected");
    check(!api_json_find_field("{\"a\":\"unterm", 12U, "a", &dummy), "unterminated string rejected");
    check(!api_json_find_field("{\"a\":1", 6U, "b", &dummy), "truncated object rejected");

    char tiny[12];
    struct api_jbuf small_jb;
    api_jbuf_init_buf(&small_jb, tiny, sizeof(tiny));
    api_jbuf_obj_begin(&small_jb);
    api_jbuf_kv_str(&small_jb, "long_key", "exceeds_12_bytes");
    api_jbuf_obj_end(&small_jb);
    check(!api_jbuf_ok(&small_jb), "fixed jbuf sets overflow cleanly");
}

/* ======================== MAIN TEST SUITE ======================== */

int main(int argc, char **argv) {
    if (argc >= 3 && strcmp(argv[1], "--exec-applet") == 0) {
        if (strcmp(argv[2], "oronix-api") == 0) {
            return oronix_api_main(argc - 2, argv + 2);
        }
        return oronix_termux_compat_dispatch(argv[2], argc - 2, argv + 2);
    }

    ssize_t rl = readlink("/proc/self/exe", g_self_exe, sizeof(g_self_exe) - 1U);
    if (rl > 0 && (size_t)rl < sizeof(g_self_exe)) {
        g_self_exe[rl] = '\0';
    } else {
        snprintf(g_self_exe, sizeof(g_self_exe), "%s", argv[0]);
    }

    test_protocol_and_applets();
    test_json_builder_and_parser();

    /* Start live AF_UNIX SOCK_SEQPACKET + SCM_RIGHTS mock server */
    char tmp_dir[] = "/tmp/oronix-api-test-XXXXXX";
    check(mkdtemp(tmp_dir) != NULL, "mkdtemp");

    char sock_path[300];
    int sn = snprintf(sock_path, sizeof(sock_path), "%s/api.sock", tmp_dir);
    check(sn > 0 && (size_t)sn < sizeof(sock_path), "format sock_path");

    struct mock_server srv;
    memset(&srv, 0, sizeof(srv));
    pthread_mutex_init(&srv.mu, NULL);
    snprintf(srv.tmp_dir, sizeof(srv.tmp_dir), "%s", tmp_dir);
    snprintf(srv.mock_photo_path, sizeof(srv.mock_photo_path), "%s/mock.jpg", tmp_dir);

    /* Create deterministic synthetic JPEG binary (with NUL bytes and high bytes!) */
    srv.expected_photo_len = sizeof(srv.expected_photo);
    srv.expected_photo[0] = 0xFF; srv.expected_photo[1] = 0xD8;
    srv.expected_photo[2] = 0xFF; srv.expected_photo[3] = 0xE0;
    for (size_t i = 4U; i + 2U < srv.expected_photo_len; i++) {
        srv.expected_photo[i] = (uint8_t)((i * 37U + 13U) & 0xFFU);
    }
    srv.expected_photo[srv.expected_photo_len - 2U] = 0xFF;
    srv.expected_photo[srv.expected_photo_len - 1U] = 0xD9;

    int mpfd = open(srv.mock_photo_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    check(mpfd >= 0, "create mock photo file");
    check(api_write_all(mpfd, srv.expected_photo, srv.expected_photo_len) == 0, "write mock photo");
    check(close(mpfd) == 0, "close mock photo");

    srv.listen_fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    check(srv.listen_fd >= 0, "create mock SOCK_SEQPACKET");

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t slen = strlen(sock_path);
    check(slen < sizeof(addr.sun_path), "sock_path fits in sun_path");
    memcpy(addr.sun_path, sock_path, slen + 1U);
    check(bind(srv.listen_fd, (struct sockaddr *)&addr, sizeof(addr)) == 0, "bind mock socket");
    check(listen(srv.listen_fd, 16) == 0, "listen mock socket");

    pthread_t th;
    check(pthread_create(&th, NULL, mock_server_thread, &srv) == 0, "start mock server thread");

    /* 1. Native oronix-api basic calls, --raw, --plain, list-applets, --version */
    {
        char *a_ver[] = { "--version", NULL };
        struct proc_result r = run_applet("oronix-api", a_ver, NULL, NULL);
        check(r.exit_code == 0 && strstr(r.out, "oronix-api ") != NULL, "oronix-api --version");

        char *a_list[] = { "list-applets", NULL };
        r = run_applet("oronix-api", a_list, NULL, NULL);
        check(r.exit_code == 0 && strstr(r.out, "oronix-api\n") != NULL &&
              strstr(r.out, "termux-open-url\n") != NULL, "list-applets output");

        char *a_status[] = { "--sock", sock_path, "status", NULL };
        r = run_applet("oronix-api", a_status, NULL, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"ready\":true") != NULL, "oronix-api status");

        char *a_raw[] = { "--sock", sock_path, "--raw", "caps", NULL };
        r = run_applet("oronix-api", a_raw, NULL, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"ok\":true") != NULL &&
              strstr(r.out, "\"camera\":\"allow\"") != NULL, "oronix-api --raw caps");

        char *a_dinfo[] = { "device-info", NULL };
        r = run_applet("oronix-api", a_dinfo, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"sdk\":35") != NULL, "oronix-api device-info via env sock");

        char *a_net[] = { "network-info", NULL };
        r = run_applet("oronix-api", a_net, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"wifi\"") != NULL, "oronix-api network-info");

        char *a_bt[] = { "bt-status", NULL };
        r = run_applet("oronix-api", a_bt, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "OronixPhone") != NULL, "oronix-api bt-status");

        char *a_nfc[] = { "nfc-status", NULL };
        r = run_applet("oronix-api", a_nfc, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"supported\":true") != NULL, "oronix-api nfc-status");

        char *a_br[] = { "brightness", "auto", NULL };
        r = run_applet("oronix-api", a_br, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api brightness auto");

        char *a_vol[] = { "volume", "music", "9", NULL };
        r = run_applet("oronix-api", a_vol, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api volume music 9");

        char *a_vib[] = { "vibrate", "-d", "150", "-f", NULL };
        r = run_applet("oronix-api", a_vib, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api vibrate");

        char *a_torch[] = { "torch", "off", NULL };
        r = run_applet("oronix-api", a_torch, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api torch off");

        char *a_tts[] = { "tts", "-l", "en", "Hello", "world", NULL };
        r = run_applet("oronix-api", a_tts, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api tts");

        char *a_toast[] = { "toast", "-s", "Quick", "msg", NULL };
        r = run_applet("oronix-api", a_toast, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api toast");

        char *a_npost[] = { "notify", "post", "-t", "T", "-c", "C", "-i", "id1", NULL };
        r = run_applet("oronix-api", a_npost, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api notify post");

        char *a_nlist[] = { "notify", "list", NULL };
        r = run_applet("oronix-api", a_nlist, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"id\":\"n1\"") != NULL, "oronix-api notify list");

        char *a_nrm[] = { "notify", "remove", "id1", NULL };
        r = run_applet("oronix-api", a_nrm, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api notify remove");

        char *a_dlg[] = { "dialog", "confirm", "-t", "Proceed?", NULL };
        r = run_applet("oronix-api", a_dlg, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"text\":\"yes\"") != NULL, "oronix-api dialog");

        char *a_cset[] = { "clipboard-set", "hello", "clip", NULL };
        r = run_applet("oronix-api", a_cset, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api clipboard-set");

        char *a_bio[] = { "biometric", "-t", "Auth", NULL };
        r = run_applet("oronix-api", a_bio, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "AUTH_RESULT_SUCCESS") != NULL, "oronix-api biometric");

        char *a_loc[] = { "location", "-p", "gps", "-r", "once", NULL };
        r = run_applet("oronix-api", a_loc, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "35.6895") != NULL, "oronix-api location");

        char *a_wifi[] = { "wifi-info", NULL };
        r = run_applet("oronix-api", a_wifi, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "OronixNet") != NULL, "oronix-api wifi-info");

        char *a_wscan[] = { "wifi-scan", NULL };
        r = run_applet("oronix-api", a_wscan, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "aa:bb:cc:dd:ee:ff") != NULL, "oronix-api wifi-scan");

        char *a_cinfo[] = { "camera-info", NULL };
        r = run_applet("oronix-api", a_cinfo, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"facing\":\"back\"") != NULL, "oronix-api camera-info");

        char *a_btscan[] = { "bt-scan", "-d", "1000", NULL };
        r = run_applet("oronix-api", a_btscan, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "11:22:33:44:55:66") != NULL, "oronix-api bt-scan");

        char *a_btstream[] = { "bt-scan", "-d", "1000", "--stream", NULL };
        r = run_applet("oronix-api", a_btstream, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "11:22:33:44:55:66") != NULL, "oronix-api bt-scan --stream");

        char *a_irf[] = { "ir-frequencies", NULL };
        r = run_applet("oronix-api", a_irf, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "30000") != NULL, "oronix-api ir-frequencies");

        char *a_irt[] = { "ir-transmit", "-f", "38000", "500,500", NULL };
        r = run_applet("oronix-api", a_irt, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api ir-transmit");
    }

    /* 2. Streaming VAPI_MSG_EVENT + early VAPI_MSG_CANCEL on -n 2 */
    {
        pthread_mutex_lock(&srv.mu);
        int prev_cancel = srv.cancel_count;
        pthread_mutex_unlock(&srv.mu);

        char *a_sens[] = { "sensor", "-s", "accel,gyro", "-n", "2", "-d", "10", NULL };
        struct proc_result r = run_applet("oronix-api", a_sens, sock_path, NULL);
        check(r.exit_code == 0, "sensor stream exits 0");
        check(strstr(r.out, "\"seq\":1") != NULL && strstr(r.out, "\"seq\":2") != NULL,
            "sensor stream prints 2 data events");
        check(strstr(r.out, "\"seq\":3") == NULL, "sensor stream stopped cleanly at limit=2");
        check(strstr(r.out, "prompt") == NULL, "ACTION_REQUIRED event not printed to JSON stdout");

        /* Give server thread a brief moment to record cancel packet */
        for (int tries = 0; tries < 20; tries++) {
            pthread_mutex_lock(&srv.mu);
            int cur = srv.cancel_count;
            pthread_mutex_unlock(&srv.mu);
            if (cur > prev_cancel) break;
            (void)poll(NULL, 0, 10);
        }
        pthread_mutex_lock(&srv.mu);
        int new_cancel = srv.cancel_count;
        check(strstr(srv.last_params, "\"sensors\":[\"accel\",\"gyro\"]") != NULL,
            "sensor stream encoded sensors array");
        pthread_mutex_unlock(&srv.mu);
        check(new_cancel == prev_cancel + 1, "server received VAPI_MSG_CANCEL on early limit stop");
    }

    /* 3. Guest -> Host SCM_RIGHTS FD passing (oronix-api share --file & termux-share <file>) */
    {
        char share_file[320];
        snprintf(share_file, sizeof(share_file), "%s/hello_share.txt", tmp_dir);
        const char *share_body = "ORONIX_API_GUEST_TO_HOST_FD_PAYLOAD_1234567890!\n";
        int sfd = open(share_file, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        check(sfd >= 0, "create share test file");
        check(api_write_all(sfd, share_body, strlen(share_body)) == 0, "write share test file");
        check(close(sfd) == 0, "close share test file");

        char *a_share[] = { "share", "-a", "send", "-t", "MyFile", "--file", share_file, NULL };
        struct proc_result r = run_applet("oronix-api", a_share, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api share --file exits 0");

        pthread_mutex_lock(&srv.mu);
        check(srv.received_share_had_fd, "server received SCM_RIGHTS FD for oronix-api share");
        check(srv.received_share_len == strlen(share_body) &&
              memcmp(srv.received_share, share_body, srv.received_share_len) == 0,
            "server read exact bytes from Guest->Host FD (oronix-api share)");
        check(strstr(srv.last_params, "\"filename\":\"hello_share.txt\"") != NULL &&
              strstr(srv.last_params, "\"content_type\":\"text/plain\"") != NULL,
            "share inferred filename and mime");
        srv.received_share_had_fd = false;
        srv.received_share_len = 0U;
        pthread_mutex_unlock(&srv.mu);

        /* Now verify termux-share <file> */
        char *t_sh[] = { "-a", "send", "-c", "text/plain", "-t", "TermuxFile", share_file, NULL };
        r = run_applet("termux-share", t_sh, sock_path, NULL);
        check(r.exit_code == 0, "termux-share <file> exits 0");
        pthread_mutex_lock(&srv.mu);
        check(srv.received_share_had_fd && srv.received_share_len == strlen(share_body) &&
              memcmp(srv.received_share, share_body, srv.received_share_len) == 0,
            "server read exact bytes from Guest->Host FD (termux-share)");
        pthread_mutex_unlock(&srv.mu);

        /* Also test termux-share reading stdin text (no file -> defaults to action=send) */
        char *t_sh_in[] = { "-t", "PipeNote", NULL };
        r = run_applet("termux-share", t_sh_in, sock_path, "shared via stdin");
        check(r.exit_code == 0, "termux-share stdin exits 0");
        pthread_mutex_lock(&srv.mu);
        check(!srv.received_share_had_fd &&
              strstr(srv.last_params, "\"text\":\"shared via stdin\"") != NULL &&
              strstr(srv.last_params, "\"action\":\"send\"") != NULL,
            "termux-share stdin default action=send and text");
        pthread_mutex_unlock(&srv.mu);

        unlink(share_file);
    }

    /* 4. Host -> Guest SCM_RIGHTS FD passing (camera-photo & termux-camera-photo) */
    {
        char out_jpg1[320], out_jpg2[320];
        snprintf(out_jpg1, sizeof(out_jpg1), "%s/captured1.jpg", tmp_dir);
        snprintf(out_jpg2, sizeof(out_jpg2), "%s/captured2.jpg", tmp_dir);

        char *a_photo[] = { "camera-photo", "-c", "0", "-o", out_jpg1, "--quality", "92", NULL };
        struct proc_result r = run_applet("oronix-api", a_photo, sock_path, NULL);
        check(r.exit_code == 0, "oronix-api camera-photo -o exits 0");

        int fd1 = open(out_jpg1, O_RDONLY | O_CLOEXEC);
        check(fd1 >= 0, "open captured1.jpg");
        uint8_t got[8192];
        size_t got_len = 0U;
        for (;;) {
            ssize_t n = read(fd1, got + got_len, sizeof(got) - got_len);
            if (n <= 0) break;
            got_len += (size_t)n;
        }
        close(fd1);
        check(got_len == srv.expected_photo_len &&
              memcmp(got, srv.expected_photo, got_len) == 0,
            "oronix-api camera-photo wrote exact Host->Guest JPEG bytes");

        /* Test stdout binary streaming with -o - */
        char *a_photo_stdout[] = { "camera-photo", "-o", "-", NULL };
        r = run_applet("oronix-api", a_photo_stdout, sock_path, NULL);
        check(r.exit_code == 0 && r.out_len == srv.expected_photo_len &&
              memcmp(r.out, srv.expected_photo, r.out_len) == 0,
            "oronix-api camera-photo -o - wrote exact raw JPEG to stdout");

        /* Test termux-camera-photo -c 1 <out_jpg2> */
        char *t_photo[] = { "-c", "1", out_jpg2, NULL };
        r = run_applet("termux-camera-photo", t_photo, sock_path, NULL);
        check(r.exit_code == 0 && r.out_len == 0U, "termux-camera-photo exits 0 with silent stdout");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"camera_id\":\"1\"") != NULL,
            "termux-camera-photo passed camera_id=1");
        pthread_mutex_unlock(&srv.mu);

        int fd2 = open(out_jpg2, O_RDONLY | O_CLOEXEC);
        check(fd2 >= 0, "open captured2.jpg");
        got_len = 0U;
        for (;;) {
            ssize_t n = read(fd2, got + got_len, sizeof(got) - got_len);
            if (n <= 0) break;
            got_len += (size_t)n;
        }
        close(fd2);
        check(got_len == srv.expected_photo_len &&
              memcmp(got, srv.expected_photo, got_len) == 0,
            "termux-camera-photo wrote exact Host->Guest JPEG bytes");

        unlink(out_jpg1);
        unlink(out_jpg2);
    }

    /* 5. All remaining Termux compat applets (exact 24/24 coverage!) */
    {
        /* termux-battery-status */
        struct proc_result r = run_applet("termux-battery-status", NULL, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"percentage\":88") != NULL &&
              strstr(r.out, "\"ok\":true") == NULL,
            "termux-battery-status unwraps data JSON");

        /* termux-brightness */
        char *t_br1[] = { "180", NULL };
        r = run_applet("termux-brightness", t_br1, sock_path, NULL);
        check(r.exit_code == 0, "termux-brightness 180 exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"brightness\":180") != NULL &&
              strstr(srv.last_params, "\"auto\":false") != NULL, "termux-brightness numeric params");
        pthread_mutex_unlock(&srv.mu);

        char *t_br2[] = { "auto", NULL };
        r = run_applet("termux-brightness", t_br2, sock_path, NULL);
        check(r.exit_code == 0, "termux-brightness auto exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"auto\":true") != NULL, "termux-brightness auto params");
        pthread_mutex_unlock(&srv.mu);

        /* termux-volume (list + set) */
        r = run_applet("termux-volume", NULL, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"stream\":\"music\"") != NULL,
            "termux-volume list outputs array");
        char *t_vol[] = { "music", "10", NULL };
        r = run_applet("termux-volume", t_vol, sock_path, NULL);
        check(r.exit_code == 0, "termux-volume set exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"stream\":\"music\"") != NULL &&
              strstr(srv.last_params, "\"volume\":10") != NULL, "termux-volume set params");
        pthread_mutex_unlock(&srv.mu);

        /* termux-vibrate */
        char *t_vib[] = { "-d", "250", "-f", NULL };
        r = run_applet("termux-vibrate", t_vib, sock_path, NULL);
        check(r.exit_code == 0, "termux-vibrate exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"duration_ms\":250") != NULL &&
              strstr(srv.last_params, "\"force\":true") != NULL, "termux-vibrate flags");
        pthread_mutex_unlock(&srv.mu);

        /* termux-torch */
        char *t_torch[] = { "on", NULL };
        r = run_applet("termux-torch", t_torch, sock_path, NULL);
        check(r.exit_code == 0, "termux-torch on exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"enabled\":true") != NULL, "termux-torch enabled=true");
        pthread_mutex_unlock(&srv.mu);

        /* termux-tts-speak (stdin + flags) */
        char *t_tts[] = { "-l", "en", "-n", "US", "-p", "1.25", "-r", "0.9", NULL };
        r = run_applet("termux-tts-speak", t_tts, sock_path, "Speak from stdin\n");
        check(r.exit_code == 0, "termux-tts-speak stdin exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"text\":\"Speak from stdin\"") != NULL &&
              strstr(srv.last_params, "\"language\":\"en\"") != NULL &&
              strstr(srv.last_params, "\"pitch\":1.25") != NULL, "termux-tts-speak params");
        pthread_mutex_unlock(&srv.mu);

        /* termux-sensor (-l, -c, -s -n -d) */
        char *t_sl[] = { "-l", NULL };
        r = run_applet("termux-sensor", t_sl, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "Accelerometer") != NULL, "termux-sensor -l");
        char *t_sc[] = { "-c", NULL };
        r = run_applet("termux-sensor", t_sc, sock_path, NULL);
        check(r.exit_code == 0, "termux-sensor -c cleanup");
        char *t_ss[] = { "-s", "Accelerometer", "-n", "1", "-d", "25", NULL };
        r = run_applet("termux-sensor", t_ss, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"seq\":1") != NULL, "termux-sensor -s -n 1");

        /* termux-toast (flags + stdin) */
        char *t_toast[] = { "-s", "-g", "top", NULL };
        r = run_applet("termux-toast", t_toast, sock_path, "Hello Toast\n");
        check(r.exit_code == 0, "termux-toast stdin exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"text\":\"Hello Toast\"") != NULL &&
              strstr(srv.last_params, "\"short\":true") != NULL &&
              strstr(srv.last_params, "\"gravity\":\"top\"") != NULL, "termux-toast flags");
        pthread_mutex_unlock(&srv.mu);

        /* termux-notification, termux-notification-list, termux-notification-remove */
        char *t_not[] = { "-t", "Build", "-i", "b1", "--priority", "high", "--ongoing",
                          "--button1", "Open", NULL };
        r = run_applet("termux-notification", t_not, sock_path, "Build succeeded\n");
        check(r.exit_code == 0, "termux-notification exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"title\":\"Build\"") != NULL &&
              strstr(srv.last_params, "\"content\":\"Build succeeded\"") != NULL &&
              strstr(srv.last_params, "\"id\":\"b1\"") != NULL &&
              strstr(srv.last_params, "\"priority\":\"high\"") != NULL &&
              strstr(srv.last_params, "\"ongoing\":true") != NULL &&
              strstr(srv.last_params, "\"button1\":\"Open\"") != NULL,
            "termux-notification flags + stdin content");
        pthread_mutex_unlock(&srv.mu);

        r = run_applet("termux-notification-list", NULL, sock_path, NULL);
        check(r.exit_code == 0 && r.out[0] == '[' && strstr(r.out, "\"id\":\"n1\"") != NULL,
            "termux-notification-list unwraps notifications array");

        char *t_nrm[] = { "b1", NULL };
        r = run_applet("termux-notification-remove", t_nrm, sock_path, NULL);
        check(r.exit_code == 0, "termux-notification-remove exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strcmp(srv.last_method, "ui.notify.remove") == 0 &&
              strstr(srv.last_params, "\"id\":\"b1\"") != NULL, "termux-notification-remove id");
        pthread_mutex_unlock(&srv.mu);

        /* termux-dialog (radio/confirm/text/checkbox/spinner/date/time) */
        char *t_dlg[] = { "radio", "-t", "Pick one", "-v", "alpha, beta, gamma", NULL };
        r = run_applet("termux-dialog", t_dlg, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"text\":\"yes\"") != NULL,
            "termux-dialog radio response");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"widget\":\"radio\"") != NULL &&
              strstr(srv.last_params, "\"values\":[\"alpha\",\"beta\",\"gamma\"]") != NULL,
            "termux-dialog radio params");
        pthread_mutex_unlock(&srv.mu);

        /* termux-clipboard-get (plain UTF-8 text!) & termux-clipboard-set (stdin) */
        r = run_applet("termux-clipboard-get", NULL, sock_path, NULL);
        const char want_clip[] = "Hello \"Oronix\"\nLine2 \xF0\x9F\x9A\x80";
        check(r.exit_code == 0 && r.out_len == sizeof(want_clip) - 1U &&
              memcmp(r.out, want_clip, r.out_len) == 0,
            "termux-clipboard-get outputs exact unescaped UTF-8 text");

        char *a_cget_plain[] = { "--plain", "clipboard-get", NULL };
        r = run_applet("oronix-api", a_cget_plain, sock_path, NULL);
        check(r.exit_code == 0 && r.out_len == sizeof(want_clip) - 1U &&
              memcmp(r.out, want_clip, r.out_len) == 0,
            "oronix-api --plain clipboard-get outputs exact text");

        r = run_applet("termux-clipboard-set", NULL, sock_path, "clip\nline2");
        check(r.exit_code == 0, "termux-clipboard-set stdin exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"text\":\"clip\\nline2\"") != NULL,
            "termux-clipboard-set preserves newlines");
        pthread_mutex_unlock(&srv.mu);

        /* termux-fingerprint */
        r = run_applet("termux-fingerprint", NULL, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "AUTH_RESULT_SUCCESS") != NULL,
            "termux-fingerprint");

        /* termux-location (once & updates stream) */
        char *t_loc1[] = { "-p", "network", "-r", "last", NULL };
        r = run_applet("termux-location", t_loc1, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "35.6895") != NULL, "termux-location last");
        pthread_mutex_lock(&srv.mu);
        check(strcmp(srv.last_method, "location.get") == 0 &&
              strstr(srv.last_params, "\"provider\":\"network\"") != NULL &&
              strstr(srv.last_params, "\"request\":\"last\"") != NULL,
            "termux-location params");
        pthread_mutex_unlock(&srv.mu);

        char *t_loc2[] = { "-p", "gps", "-r", "updates", NULL };
        r = run_applet("termux-location", t_loc2, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "\"seq\":1") != NULL &&
              strstr(r.out, "\"seq\":2") != NULL, "termux-location -r updates stream");

        /* termux-wifi-connectioninfo, termux-wifi-scaninfo, termux-camera-info */
        r = run_applet("termux-wifi-connectioninfo", NULL, sock_path, NULL);
        check(r.exit_code == 0 && strstr(r.out, "OronixNet") != NULL, "termux-wifi-connectioninfo");

        r = run_applet("termux-wifi-scaninfo", NULL, sock_path, NULL);
        check(r.exit_code == 0 && r.out[0] == '[' && strstr(r.out, "aa:bb:cc:dd:ee:ff") != NULL,
            "termux-wifi-scaninfo unwraps results array");

        r = run_applet("termux-camera-info", NULL, sock_path, NULL);
        check(r.exit_code == 0 && r.out[0] == '[' && strstr(r.out, "\"facing\":\"back\"") != NULL,
            "termux-camera-info unwraps cameras array");

        /* termux-infrared-frequencies & termux-infrared-transmit */
        r = run_applet("termux-infrared-frequencies", NULL, sock_path, NULL);
        check(r.exit_code == 0 && r.out[0] == '[' && strstr(r.out, "30000") != NULL,
            "termux-infrared-frequencies unwraps frequencies array");

        char *t_ir[] = { "-f", "38000", "100,200,300", NULL };
        r = run_applet("termux-infrared-transmit", t_ir, sock_path, NULL);
        check(r.exit_code == 0, "termux-infrared-transmit exits 0");
        pthread_mutex_lock(&srv.mu);
        check(strstr(srv.last_params, "\"frequency\":38000") != NULL &&
              strstr(srv.last_params, "\"pattern\":[100,200,300]") != NULL,
            "termux-infrared-transmit frequency + integer pattern array");
        pthread_mutex_unlock(&srv.mu);
    }

    /* 6. termux-open-url: BOTH xdg-open execv delegation AND ui.share fallback */
    {
        char fake_xdg[320];
        snprintf(fake_xdg, sizeof(fake_xdg), "%s/fake-xdg-open", tmp_dir);
        int xfd = open(fake_xdg, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0700);
        check(xfd >= 0, "create fake xdg-open script");
        const char *script = "#!/bin/sh\nprintf 'XDG_OPEN:%s\\n' \"$1\"\n";
        check(api_write_all(xfd, script, strlen(script)) == 0, "write fake xdg-open");
        check(close(xfd) == 0, "close fake xdg-open");

        char *argv_exec[] = { g_self_exe, "--exec-applet", "termux-open-url", "https://example.org/a", NULL };
        struct proc_result r = run_exec_full(g_self_exe, argv_exec, sock_path, fake_xdg, NULL, 0U, 0, 0);
        check(r.exit_code == 0 && strcmp(r.out, "XDG_OPEN:https://example.org/a\n") == 0,
            "termux-open-url delegates via execv to ORONIX_XDG_OPEN");
        unlink(fake_xdg);

        /* Fallback when xdg-open is absent -> ui.share action=view */
        char missing_xdg[320];
        snprintf(missing_xdg, sizeof(missing_xdg), "%s/does-not-exist", tmp_dir);
        r = run_exec_full(g_self_exe, argv_exec, sock_path, missing_xdg, NULL, 0U, 0, 0);
        check(r.exit_code == 0, "termux-open-url falls back cleanly to ui.share");
        pthread_mutex_lock(&srv.mu);
        check(strcmp(srv.last_method, "ui.share") == 0 &&
              strstr(srv.last_params, "\"action\":\"view\"") != NULL &&
              strstr(srv.last_params, "\"url\":\"https://example.org/a\"") != NULL,
            "termux-open-url fallback sends ui.share action=view");
        pthread_mutex_unlock(&srv.mu);
    }

    /* 7. Signal-safe SIGINT cancellation -> sends VAPI_MSG_CANCEL and exits 130 */
    {
        pthread_mutex_lock(&srv.mu);
        srv.force_mode = 2; /* wait for cancel */
        int prev_cancel = srv.cancel_count;
        pthread_mutex_unlock(&srv.mu);

        char *argv_sig[] = { g_self_exe, "--exec-applet", "oronix-api", "--sock", sock_path, "dialog", "confirm", NULL };
        struct proc_result r = run_exec_full(g_self_exe, argv_sig, NULL, NULL, NULL, 0U, 120, SIGINT);
        check(r.exit_code == 130, "SIGINT causes clean exit code 130");

        for (int tries = 0; tries < 25; tries++) {
            pthread_mutex_lock(&srv.mu);
            int cur = srv.cancel_count;
            pthread_mutex_unlock(&srv.mu);
            if (cur > prev_cancel) break;
            (void)poll(NULL, 0, 10);
        }
        pthread_mutex_lock(&srv.mu);
        int new_cancel = srv.cancel_count;
        pthread_mutex_unlock(&srv.mu);
        check(new_cancel == prev_cancel + 1, "SIGINT delivered VAPI_MSG_CANCEL to server");

        /* SIGTERM -> exit 143 + VAPI_MSG_CANCEL */
        prev_cancel = new_cancel;
        r = run_exec_full(g_self_exe, argv_sig, NULL, NULL, NULL, 0U, 120, SIGTERM);
        check(r.exit_code == 143, "SIGTERM causes clean exit code 143");
        for (int tries = 0; tries < 25; tries++) {
            pthread_mutex_lock(&srv.mu);
            int cur = srv.cancel_count;
            pthread_mutex_unlock(&srv.mu);
            if (cur > prev_cancel) break;
            (void)poll(NULL, 0, 10);
        }
        pthread_mutex_lock(&srv.mu);
        new_cancel = srv.cancel_count;
        srv.force_mode = 0;
        pthread_mutex_unlock(&srv.mu);
        check(new_cancel == prev_cancel + 1, "SIGTERM delivered VAPI_MSG_CANCEL to server");
    }

    /* 8. Error handling: timeout, policy error JSON, negative errno, bad magic, EOF, usage */
    {
        /* Timeout */
        pthread_mutex_lock(&srv.mu);
        srv.force_mode = 2;
        pthread_mutex_unlock(&srv.mu);
        char *a_to[] = { "--sock", sock_path, "--timeout", "120", "battery", NULL };
        struct proc_result r = run_applet("oronix-api", a_to, NULL, NULL);
        check(r.exit_code == 1 && strstr(r.err, "timed out") != NULL, "timeout exits 1 with message");

        /* Policy error JSON */
        pthread_mutex_lock(&srv.mu);
        srv.force_mode = 3;
        pthread_mutex_unlock(&srv.mu);
        char *a_pol[] = { "camera-info", NULL };
        r = run_applet("oronix-api", a_pol, sock_path, NULL);
        check(r.exit_code == 1 && strstr(r.err, "policy_denied") != NULL &&
              strstr(r.err, "Camera domain is OFF") != NULL, "API JSON error propagated to stderr");

        /* Negative errno in header */
        pthread_mutex_lock(&srv.mu);
        srv.force_mode = 4;
        pthread_mutex_unlock(&srv.mu);
        r = run_applet("oronix-api", a_pol, sock_path, NULL);
        check(r.exit_code == 1 && strstr(r.err, "failed") != NULL, "negative errno exits 1");

        /* Bad protocol magic */
        pthread_mutex_lock(&srv.mu);
        srv.force_mode = 1;
        pthread_mutex_unlock(&srv.mu);
        r = run_applet("oronix-api", a_pol, sock_path, NULL);
        check(r.exit_code == 1 && strstr(r.err, "protocol mismatch") != NULL, "bad magic rejected");

        /* Premature EOF */
        pthread_mutex_lock(&srv.mu);
        srv.force_mode = 5;
        pthread_mutex_unlock(&srv.mu);
        r = run_applet("oronix-api", a_pol, sock_path, NULL);
        check(r.exit_code == 1 && strstr(r.err, "connection closed") != NULL, "early EOF rejected");

        pthread_mutex_lock(&srv.mu);
        srv.force_mode = 0;
        pthread_mutex_unlock(&srv.mu);

        /* Missing socket */
        char *a_nosock[] = { "--sock", "/tmp/nonexistent-oronix-api-999.sock", "status", NULL };
        r = run_applet("oronix-api", a_nosock, NULL, NULL);
        check(r.exit_code == 1 && strstr(r.err, "cannot connect") != NULL, "missing socket error");

        /* Usage errors (exit 2) */
        char *a_bad_br[] = { "brightness", "999", NULL };
        r = run_applet("oronix-api", a_bad_br, sock_path, NULL);
        check(r.exit_code == 2, "invalid brightness returns exit 2");

        char *a_bad_ir[] = { "-f", "38000", "100,abc", NULL };
        r = run_applet("termux-infrared-transmit", a_bad_ir, sock_path, NULL);
        check(r.exit_code == 2, "invalid IR pattern returns exit 2");

        char *a_bad_sub[] = { "no-such-command", NULL };
        r = run_applet("oronix-api", a_bad_sub, sock_path, NULL);
        check(r.exit_code == 2, "unknown subcommand returns exit 2");
    }

    /* 9. Multi-call binary & symlink dispatch (when ./oronix-api-tools is present, e.g. make test-cli) */
    if (access("./oronix-api-tools", X_OK) == 0) {
        char cwd_buf[3500];
        check(getcwd(cwd_buf, sizeof(cwd_buf)) != NULL, "getcwd for oronix-api-tools");
        char tools_real[4096];
        int tn = snprintf(tools_real, sizeof(tools_real), "%s/oronix-api-tools", cwd_buf);
        check(tn > 0 && (size_t)tn < sizeof(tools_real), "format tools_real");

        char *av_ver[] = { "oronix-api-tools", "--version", NULL };
        struct proc_result r = run_exec_full(tools_real, av_ver, NULL, NULL, NULL, 0U, 0, 0);
        check(r.exit_code == 0 && strstr(r.out, "oronix-api-tools ") != NULL,
            "oronix-api-tools --version");

        char *av_sub[] = { "oronix-api-tools", "termux-battery-status", NULL };
        r = run_exec_full(tools_real, av_sub, sock_path, NULL, NULL, 0U, 0, 0);
        check(r.exit_code == 0 && strstr(r.out, "\"percentage\":88") != NULL,
            "oronix-api-tools <applet> dispatch");

        char sym_path[320];
        snprintf(sym_path, sizeof(sym_path), "%s/termux-battery-status", tmp_dir);
        check(symlink(tools_real, sym_path) == 0, "create termux-battery-status symlink");
        char *av_sym[] = { sym_path, NULL };
        r = run_exec_full(sym_path, av_sym, sock_path, NULL, NULL, 0U, 0, 0);
        check(r.exit_code == 0 && strstr(r.out, "\"percentage\":88") != NULL,
            "symlink basename(argv[0]) multi-call dispatch");
        unlink(sym_path);
    }

    /* Clean shutdown */
    srv.stop = 1;
    shutdown(srv.listen_fd, SHUT_RDWR);
    close(srv.listen_fd);
    pthread_join(th, NULL);
    pthread_mutex_destroy(&srv.mu);
    unlink(sock_path);
    unlink(srv.mock_photo_path);
    rmdir(tmp_dir);

    printf("test_oronix_api PASSED (%d assertions)\n", g_passed);
    return 0;
}
