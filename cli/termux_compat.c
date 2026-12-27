#define _POSIX_C_SOURCE 200809L

#include "api_client.h"

#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

/* Exact 24 compat applets matching ApiBridgeLogic.TERMUX_COMPAT_APPLETS. */
const char *const k_oronix_termux_applets[] = {
    "termux-battery-status",
    "termux-brightness",
    "termux-volume",
    "termux-vibrate",
    "termux-torch",
    "termux-tts-speak",
    "termux-sensor",
    "termux-toast",
    "termux-notification",
    "termux-notification-remove",
    "termux-notification-list",
    "termux-dialog",
    "termux-share",
    "termux-clipboard-get",
    "termux-clipboard-set",
    "termux-fingerprint",
    "termux-location",
    "termux-wifi-connectioninfo",
    "termux-wifi-scaninfo",
    "termux-camera-info",
    "termux-camera-photo",
    "termux-infrared-frequencies",
    "termux-infrared-transmit",
    "termux-open-url"
};

const size_t k_oronix_termux_applet_count =
    sizeof(k_oronix_termux_applets) / sizeof(k_oronix_termux_applets[0]);

int oronix_termux_is_compat_applet(const char *name) {
    if (!name || name[0] == '\0') return 0;
    for (size_t i = 0; i < k_oronix_termux_applet_count; i++) {
        if (strcmp(name, k_oronix_termux_applets[i]) == 0) {
            return 1;
        }
    }
    return 0;
}

struct termux_stream_ctx {
    int64_t limit;
    int64_t seen;
};

static int termux_on_event(const struct api_event *ev, void *userdata) {
    struct termux_stream_ctx *ctx = (struct termux_stream_ctx *)userdata;
    if (ev->event_type == (int32_t)VAPI_EVENT_ACTION_REQUIRED ||
        (ev->flags & VAPI_FLAG_ACTION_WAIT) != 0U ||
        ev->event_type == (int32_t)VAPI_EVENT_PROGRESS) {
        return 0;
    }
    const char *ptr = ev->has_data ? ev->data.ptr : ev->payload;
    size_t len = ev->has_data ? ev->data.len : ev->payload_len;
    if (ptr && len > 0U) {
        if (fwrite(ptr, 1U, len, stdout) != len) return 1;
        if (ptr[len - 1U] != '\n') fputc('\n', stdout);
        fflush(stdout);
    }
    ctx->seen++;
    if (ctx->limit > 0 && ctx->seen >= ctx->limit) {
        return 1;
    }
    return 0;
}

static int termux_call_simple(
        const char *applet,
        const char *method,
        const char *params_json,
        uint32_t timeout_ms,
        bool quiet_empty) {
    struct api_call_opts opts;
    api_call_opts_init(&opts, applet);
    opts.timeout_ms = timeout_ms;

    struct api_response resp;
    int rc = api_call(&opts, method, params_json, &resp);
    if (rc == API_EXIT_OK) {
        if (api_print_response_data(&resp, false, quiet_empty) != 0) {
            rc = API_EXIT_ERR;
        }
    }
    api_response_free(&resp);
    return rc;
}

static int termux_call_unwrap_array(
        const char *applet,
        const char *method,
        const char *array_field,
        uint32_t timeout_ms) {
    struct api_call_opts opts;
    api_call_opts_init(&opts, applet);
    opts.timeout_ms = timeout_ms;

    struct api_response resp;
    int rc = api_call(&opts, method, "{}", &resp);
    if (rc == API_EXIT_OK && resp.payload && resp.payload_len > 0U) {
        struct api_json_val dv;
        const char *ptr = resp.payload;
        size_t len = resp.payload_len;
        if (api_json_find_field(resp.payload, resp.payload_len, "data", &dv)) {
            ptr = dv.ptr;
            len = dv.len;
            if (dv.type == API_JSON_OBJECT && array_field != NULL) {
                struct api_json_val av;
                if (api_json_find_field(dv.ptr, dv.len, array_field, &av) &&
                    av.type == API_JSON_ARRAY) {
                    ptr = av.ptr;
                    len = av.len;
                }
            }
        }
        if (len > 0U) {
            if (fwrite(ptr, 1U, len, stdout) != len ||
                (ptr[len - 1U] != '\n' && fputc('\n', stdout) == EOF)) {
                rc = API_EXIT_ERR;
            }
        }
    }
    api_response_free(&resp);
    return rc;
}

static int t_noarg_array(
        const char *applet,
        const char *method,
        const char *array_field,
        int argc,
        char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) {
        printf("Usage: %s\n", applet);
        return API_EXIT_OK;
    }
    if (argc > 1) {
        fprintf(stderr, "%s: unexpected argument: %s\n", applet, argv[1]);
        return API_EXIT_USAGE;
    }
    return termux_call_unwrap_array(applet, method, array_field, VAPI_DEFAULT_TIMEOUT_MS);
}

static int t_noarg(const char *applet, const char *method, int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) {
        printf("Usage: %s\n", applet);
        return API_EXIT_OK;
    }
    if (argc > 1) {
        fprintf(stderr, "%s: unexpected argument: %s\n", applet, argv[1]);
        return API_EXIT_USAGE;
    }
    return termux_call_simple(applet, method, "{}", VAPI_DEFAULT_TIMEOUT_MS, false);
}

static int t_brightness(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) {
        printf("Usage: termux-brightness <0-255|auto>\n");
        return API_EXIT_OK;
    }
    if (argc != 2) {
        fprintf(stderr, "Usage: termux-brightness <0-255|auto>\n");
        return API_EXIT_USAGE;
    }
    struct api_jbuf jb;
    api_jbuf_init(&jb, 128U);
    api_jbuf_obj_begin(&jb);
    if (strcmp(argv[1], "auto") == 0) {
        api_jbuf_kv_bool(&jb, "auto", true);
    } else {
        int64_t val = 0;
        if (!api_parse_int64(argv[1], &val) || val < 0 || val > 255) {
            fprintf(stderr, "termux-brightness: expected 'auto' or 0..255, got: %s\n", argv[1]);
            api_jbuf_free(&jb);
            return API_EXIT_USAGE;
        }
        api_jbuf_kv_int(&jb, "brightness", val);
        api_jbuf_kv_bool(&jb, "auto", false);
    }
    api_jbuf_obj_end(&jb);
    int rc = termux_call_simple("termux-brightness", "device.brightness", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int t_volume(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) {
        printf("Usage: termux-volume [<stream> <volume>]\n");
        return API_EXIT_OK;
    }
    if (argc == 1) {
        return termux_call_unwrap_array("termux-volume", "device.volume", "streams", VAPI_DEFAULT_TIMEOUT_MS);
    }
    if (argc != 3) {
        fprintf(stderr, "Usage: termux-volume [<stream> <volume>]\n");
        return API_EXIT_USAGE;
    }
    int64_t vol = 0;
    if (!api_parse_int64(argv[2], &vol) || vol < 0 || vol > 1000) {
        fprintf(stderr, "termux-volume: invalid volume level: %s\n", argv[2]);
        return API_EXIT_USAGE;
    }
    struct api_jbuf jb;
    api_jbuf_init(&jb, 256U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str(&jb, "stream", argv[1]);
    api_jbuf_kv_int(&jb, "volume", vol);
    api_jbuf_obj_end(&jb);
    int rc = termux_call_simple("termux-volume", "device.volume", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int t_vibrate(int argc, char **argv) {
    int64_t duration_ms = 1000;
    bool force = false;
    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-vibrate [-d duration_ms] [-f]\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-f") == 0) {
            force = true;
        } else if (strcmp(a, "-d") == 0 && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &duration_ms) || duration_ms <= 0 || duration_ms > 60000) {
                fprintf(stderr, "termux-vibrate: invalid duration: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
        } else if (strncmp(a, "-d", 2) == 0 && a[2] != '\0') {
            if (!api_parse_int64(a + 2, &duration_ms) || duration_ms <= 0 || duration_ms > 60000) {
                fprintf(stderr, "termux-vibrate: invalid duration: %s\n", a + 2);
                return API_EXIT_USAGE;
            }
        } else {
            fprintf(stderr, "termux-vibrate: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        }
    }
    struct api_jbuf jb;
    api_jbuf_init(&jb, 128U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_int(&jb, "duration_ms", duration_ms);
    api_jbuf_kv_bool(&jb, "force", force);
    api_jbuf_obj_end(&jb);
    int rc = termux_call_simple("termux-vibrate", "device.vibrate", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int t_torch(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) {
        printf("Usage: termux-torch <on|off>\n");
        return API_EXIT_OK;
    }
    if (argc != 2) {
        fprintf(stderr, "Usage: termux-torch <on|off>\n");
        return API_EXIT_USAGE;
    }
    bool enabled = false;
    if (strcmp(argv[1], "on") == 0) {
        enabled = true;
    } else if (strcmp(argv[1], "off") == 0) {
        enabled = false;
    } else {
        fprintf(stderr, "termux-torch: expected 'on' or 'off', got: %s\n", argv[1]);
        return API_EXIT_USAGE;
    }
    struct api_jbuf jb;
    api_jbuf_init(&jb, 64U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_bool(&jb, "enabled", enabled);
    api_jbuf_obj_end(&jb);
    int rc = termux_call_simple("termux-torch", "device.torch", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int t_tts_speak(int argc, char **argv) {
    const char *engine = NULL, *language = NULL, *region = NULL, *variant = NULL, *stream = NULL;
    bool has_pitch = false, has_rate = false;
    double pitch = 1.0, rate = 1.0;
    int text_start = argc;

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "--") == 0) { text_start = i + 1; break; }
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-tts-speak [-e engine] [-l lang] [-n region] [-v variant] [-p pitch] [-r rate] [-s stream] [text...]\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-e") == 0 && i + 1 < argc) { engine = argv[++i]; }
        else if (strcmp(a, "-l") == 0 && i + 1 < argc) { language = argv[++i]; }
        else if (strcmp(a, "-n") == 0 && i + 1 < argc) { region = argv[++i]; }
        else if (strcmp(a, "-v") == 0 && i + 1 < argc) { variant = argv[++i]; }
        else if (strcmp(a, "-s") == 0 && i + 1 < argc) { stream = argv[++i]; }
        else if (strcmp(a, "-p") == 0 && i + 1 < argc) {
            if (!api_parse_double(argv[++i], &pitch) || pitch <= 0.0) {
                fprintf(stderr, "termux-tts-speak: invalid pitch: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
            has_pitch = true;
        } else if (strcmp(a, "-r") == 0 && i + 1 < argc) {
            if (!api_parse_double(argv[++i], &rate) || rate <= 0.0) {
                fprintf(stderr, "termux-tts-speak: invalid rate: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
            has_rate = true;
        } else if (a[0] == '-' && a[1] != '\0') {
            fprintf(stderr, "termux-tts-speak: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        } else {
            text_start = i;
            break;
        }
    }

    size_t text_len = 0U;
    char *text = (text_start < argc)
        ? api_join_args(argc, argv, text_start, &text_len)
        : api_read_stdin_all(VAPI_MAX_PAYLOAD_LEN - 1024U, true, &text_len);
    if (!text) {
        fprintf(stderr, "termux-tts-speak: failed reading text\n");
        return API_EXIT_ERR;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, VAPI_MAX_PAYLOAD_LEN);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str_n(&jb, "text", text, text_len);
    if (engine) api_jbuf_kv_str(&jb, "engine", engine);
    if (language) api_jbuf_kv_str(&jb, "language", language);
    if (region) api_jbuf_kv_str(&jb, "region", region);
    if (variant) api_jbuf_kv_str(&jb, "variant", variant);
    if (stream) api_jbuf_kv_str(&jb, "stream", stream);
    if (has_pitch) api_jbuf_kv_double(&jb, "pitch", pitch);
    if (has_rate) api_jbuf_kv_double(&jb, "rate", rate);
    api_jbuf_obj_end(&jb);
    free(text);

    int rc = API_EXIT_ERR;
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "termux-tts-speak: request payload too large\n");
    } else {
        rc = termux_call_simple("termux-tts-speak", "device.tts", jb.buf, VAPI_ACTION_TIMEOUT_MS, true);
    }
    api_jbuf_free(&jb);
    return rc;
}

static int t_sensor(int argc, char **argv) {
    bool list_mode = false;
    bool all_sensors = false;
    bool cleanup = false;
    const char *sensors_csv = NULL;
    int64_t limit = 0;
    int64_t delay_ms = -1;

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-sensor [-h] [-a] [-c] [-l] [-s sensors] [-n limit] [-d delay_ms]\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-l") == 0) { list_mode = true; }
        else if (strcmp(a, "-a") == 0) { all_sensors = true; }
        else if (strcmp(a, "-c") == 0) { cleanup = true; }
        else if (strcmp(a, "-s") == 0 && i + 1 < argc) { sensors_csv = argv[++i]; }
        else if (strcmp(a, "-n") == 0 && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &limit) || limit < 0) {
                fprintf(stderr, "termux-sensor: invalid limit: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
        } else if (strcmp(a, "-d") == 0 && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &delay_ms) || delay_ms < 0) {
                fprintf(stderr, "termux-sensor: invalid delay: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
        } else {
            fprintf(stderr, "termux-sensor: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    if (cleanup) return API_EXIT_OK;
    if (list_mode) {
        return termux_call_simple("termux-sensor", "device.sensor.list", "{}", VAPI_DEFAULT_TIMEOUT_MS, false);
    }
    if (!all_sensors && !sensors_csv) {
        fprintf(stderr, "Usage: termux-sensor [-h] [-a] [-c] [-l] [-s sensors] [-n limit] [-d delay_ms]\n");
        return API_EXIT_USAGE;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 4096U);
    api_jbuf_obj_begin(&jb);
    if (all_sensors) api_jbuf_kv_bool(&jb, "all", true);
    else api_jbuf_add_csv_strings(&jb, "sensors", sensors_csv);
    if (limit > 0) api_jbuf_kv_int(&jb, "limit", limit);
    if (delay_ms >= 0) api_jbuf_kv_int(&jb, "delay_ms", delay_ms);
    api_jbuf_obj_end(&jb);

    struct termux_stream_ctx sctx = { .limit = limit, .seen = 0 };
    struct api_call_opts opts;
    api_call_opts_init(&opts, "termux-sensor");
    opts.timeout_ms = VAPI_DEFAULT_TIMEOUT_MS;
    opts.stream = true;
    opts.on_event = termux_on_event;
    opts.on_event_ctx = &sctx;

    struct api_response resp;
    int rc = api_call(&opts, "device.sensor.stream", jb.buf, &resp);
    if (rc == API_EXIT_OK && !resp.stopped_by_cb && sctx.seen == 0) {
        if (api_print_response_data(&resp, false, true) != 0) rc = API_EXIT_ERR;
    }
    api_response_free(&resp);
    api_jbuf_free(&jb);
    return rc;
}

static int t_toast(int argc, char **argv) {
    bool is_short = false;
    const char *gravity = NULL, *bg = NULL, *fg = NULL;
    int text_start = argc;

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "--") == 0) { text_start = i + 1; break; }
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-toast [-b bgcolor] [-c color] [-g top|middle|bottom] [-s] [text...]\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-s") == 0) { is_short = true; }
        else if (strcmp(a, "-g") == 0 && i + 1 < argc) { gravity = argv[++i]; }
        else if (strcmp(a, "-b") == 0 && i + 1 < argc) { bg = argv[++i]; }
        else if (strcmp(a, "-c") == 0 && i + 1 < argc) { fg = argv[++i]; }
        else if (a[0] == '-' && a[1] != '\0') {
            fprintf(stderr, "termux-toast: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        } else {
            text_start = i;
            break;
        }
    }

    size_t text_len = 0U;
    char *text = (text_start < argc)
        ? api_join_args(argc, argv, text_start, &text_len)
        : api_read_stdin_all(VAPI_MAX_PAYLOAD_LEN - 1024U, true, &text_len);
    if (!text) {
        fprintf(stderr, "termux-toast: failed reading text\n");
        return API_EXIT_ERR;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, VAPI_MAX_PAYLOAD_LEN);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str_n(&jb, "text", text, text_len);
    api_jbuf_kv_bool(&jb, "short", is_short);
    if (gravity) api_jbuf_kv_str(&jb, "gravity", gravity);
    if (bg) api_jbuf_kv_str(&jb, "background", bg);
    if (fg) api_jbuf_kv_str(&jb, "color", fg);
    api_jbuf_obj_end(&jb);
    free(text);

    int rc = API_EXIT_ERR;
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "termux-toast: request payload too large\n");
    } else {
        rc = termux_call_simple("termux-toast", "ui.toast", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    }
    api_jbuf_free(&jb);
    return rc;
}

static int t_notification(int argc, char **argv) {
    const char *title = NULL, *content = NULL, *id = NULL;
    const char *priority = NULL, *group = NULL, *action = NULL, *vibrate = NULL;
    const char *btn1 = NULL, *btn1_act = NULL;
    const char *btn2 = NULL, *btn2_act = NULL;
    const char *btn3 = NULL, *btn3_act = NULL;
    bool ongoing = false, alert_once = false, sound = false;

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf(
                "Usage: termux-notification [-t title] [-c content] [-i id] [--priority p] "
                "[--ongoing] [--alert-once] [--sound] [--vibrate pat] [--group g] [--action act] "
                "[--button1 txt] [--button1-action act]\n");
            return API_EXIT_OK;
        }
        if ((strcmp(a, "-t") == 0 || strcmp(a, "--title") == 0) && i + 1 < argc) { title = argv[++i]; }
        else if ((strcmp(a, "-c") == 0 || strcmp(a, "--content") == 0) && i + 1 < argc) { content = argv[++i]; }
        else if ((strcmp(a, "-i") == 0 || strcmp(a, "--id") == 0) && i + 1 < argc) { id = argv[++i]; }
        else if (strcmp(a, "--priority") == 0 && i + 1 < argc) { priority = argv[++i]; }
        else if (strcmp(a, "--group") == 0 && i + 1 < argc) { group = argv[++i]; }
        else if (strcmp(a, "--action") == 0 && i + 1 < argc) { action = argv[++i]; }
        else if (strcmp(a, "--vibrate") == 0 && i + 1 < argc) { vibrate = argv[++i]; }
        else if (strcmp(a, "--ongoing") == 0) { ongoing = true; }
        else if (strcmp(a, "--alert-once") == 0) { alert_once = true; }
        else if (strcmp(a, "--sound") == 0) { sound = true; }
        else if (strcmp(a, "--button1") == 0 && i + 1 < argc) { btn1 = argv[++i]; }
        else if (strcmp(a, "--button1-action") == 0 && i + 1 < argc) { btn1_act = argv[++i]; }
        else if (strcmp(a, "--button2") == 0 && i + 1 < argc) { btn2 = argv[++i]; }
        else if (strcmp(a, "--button2-action") == 0 && i + 1 < argc) { btn2_act = argv[++i]; }
        else if (strcmp(a, "--button3") == 0 && i + 1 < argc) { btn3 = argv[++i]; }
        else if (strcmp(a, "--button3-action") == 0 && i + 1 < argc) { btn3_act = argv[++i]; }
        else {
            fprintf(stderr, "termux-notification: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    char *stdin_content = NULL;
    size_t stdin_len = 0U;
    if (!content && !isatty(STDIN_FILENO)) {
        stdin_content = api_read_stdin_all(VAPI_MAX_PAYLOAD_LEN - 2048U, true, &stdin_len);
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, VAPI_MAX_PAYLOAD_LEN);
    api_jbuf_obj_begin(&jb);
    if (title) api_jbuf_kv_str(&jb, "title", title);
    if (content) {
        api_jbuf_kv_str(&jb, "content", content);
    } else if (stdin_content && stdin_len > 0U) {
        api_jbuf_kv_str_n(&jb, "content", stdin_content, stdin_len);
    }
    if (id) api_jbuf_kv_str(&jb, "id", id);
    if (priority) api_jbuf_kv_str(&jb, "priority", priority);
    if (group) api_jbuf_kv_str(&jb, "group", group);
    if (action) api_jbuf_kv_str(&jb, "action", action);
    if (vibrate) api_jbuf_kv_str(&jb, "vibrate", vibrate);
    if (ongoing) api_jbuf_kv_bool(&jb, "ongoing", true);
    if (alert_once) api_jbuf_kv_bool(&jb, "alert_once", true);
    if (sound) api_jbuf_kv_bool(&jb, "sound", true);
    if (btn1) api_jbuf_kv_str(&jb, "button1", btn1);
    if (btn1_act) api_jbuf_kv_str(&jb, "button1_action", btn1_act);
    if (btn2) api_jbuf_kv_str(&jb, "button2", btn2);
    if (btn2_act) api_jbuf_kv_str(&jb, "button2_action", btn2_act);
    if (btn3) api_jbuf_kv_str(&jb, "button3", btn3);
    if (btn3_act) api_jbuf_kv_str(&jb, "button3_action", btn3_act);
    api_jbuf_obj_end(&jb);
    free(stdin_content);

    int rc = API_EXIT_ERR;
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "termux-notification: request payload too large\n");
    } else {
        rc = termux_call_simple("termux-notification", "ui.notify.post", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    }
    api_jbuf_free(&jb);
    return rc;
}

static int t_notification_remove(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) {
        printf("Usage: termux-notification-remove <notification-id>\n");
        return API_EXIT_OK;
    }
    if (argc != 2 || argv[1][0] == '\0') {
        fprintf(stderr, "Usage: termux-notification-remove <notification-id>\n");
        return API_EXIT_USAGE;
    }
    struct api_jbuf jb;
    api_jbuf_init(&jb, 512U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str(&jb, "id", argv[1]);
    api_jbuf_obj_end(&jb);
    int rc = termux_call_simple("termux-notification-remove", "ui.notify.remove", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int t_dialog(int argc, char **argv) {
    const char *widget = "text";
    bool has_widget = false;
    const char *title = NULL, *hint = NULL, *values = NULL, *range = NULL, *format = NULL;
    bool multiline = false, number = false, password = false;

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-dialog [confirm|text|radio|checkbox|spinner|date|time|sheet|counter|speech] "
                   "[-t title] [-i hint] [-v values] [-m] [-n] [-p] [-r range] [-d format]\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-t") == 0 && i + 1 < argc) { title = argv[++i]; }
        else if (strcmp(a, "-i") == 0 && i + 1 < argc) { hint = argv[++i]; }
        else if (strcmp(a, "-v") == 0 && i + 1 < argc) { values = argv[++i]; }
        else if (strcmp(a, "-r") == 0 && i + 1 < argc) { range = argv[++i]; }
        else if (strcmp(a, "-d") == 0 && i + 1 < argc) { format = argv[++i]; }
        else if (strcmp(a, "-m") == 0) { multiline = true; }
        else if (strcmp(a, "-n") == 0) { number = true; }
        else if (strcmp(a, "-p") == 0) { password = true; }
        else if (a[0] != '-' && !has_widget) {
            widget = a;
            has_widget = true;
        } else {
            fprintf(stderr, "termux-dialog: unknown argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, VAPI_MAX_PAYLOAD_LEN);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str(&jb, "widget", widget);
    if (title) api_jbuf_kv_str(&jb, "title", title);
    if (hint) api_jbuf_kv_str(&jb, "hint", hint);
    if (values) api_jbuf_add_csv_strings(&jb, "values", values);
    if (range) api_jbuf_kv_str(&jb, "range", range);
    if (format) api_jbuf_kv_str(&jb, "format", format);
    if (multiline) api_jbuf_kv_bool(&jb, "multiline", true);
    if (number) api_jbuf_kv_bool(&jb, "number", true);
    if (password) api_jbuf_kv_bool(&jb, "password", true);
    api_jbuf_obj_end(&jb);

    int rc = API_EXIT_ERR;
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "termux-dialog: request payload too large\n");
    } else {
        rc = termux_call_simple("termux-dialog", "ui.dialog", jb.buf, VAPI_ACTION_TIMEOUT_MS, false);
    }
    api_jbuf_free(&jb);
    return rc;
}

static int t_share(int argc, char **argv) {
    const char *action = NULL;
    const char *content_type = NULL;
    const char *title = NULL;
    const char *file_path = NULL;
    bool default_receiver = false;

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-share [-a edit|send|view] [-c content-type] [-d] [-t title] [file]\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-a") == 0 && i + 1 < argc) { action = argv[++i]; }
        else if (strcmp(a, "-c") == 0 && i + 1 < argc) { content_type = argv[++i]; }
        else if (strcmp(a, "-t") == 0 && i + 1 < argc) { title = argv[++i]; }
        else if (strcmp(a, "-d") == 0) { default_receiver = true; }
        else if (a[0] == '-' && a[1] != '\0') {
            fprintf(stderr, "termux-share: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        } else if (!file_path) {
            file_path = a;
        } else {
            fprintf(stderr, "termux-share: unexpected argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    if (!action) {
        action = file_path ? "view" : "send";
    }

    int send_fd = -1;
    struct api_jbuf jb;
    api_jbuf_init(&jb, VAPI_MAX_PAYLOAD_LEN);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str(&jb, "action", action);
    if (title) api_jbuf_kv_str(&jb, "title", title);
    if (default_receiver) api_jbuf_kv_bool(&jb, "default_receiver", true);

    if (file_path) {
        send_fd = open(file_path, O_RDONLY | O_CLOEXEC);
        if (send_fd < 0) {
            fprintf(stderr, "termux-share: cannot open %s: %s\n", file_path, strerror(errno));
            api_jbuf_free(&jb);
            return API_EXIT_ERR;
        }
        struct stat st;
        if (fstat(send_fd, &st) == 0 && S_ISREG(st.st_mode)) {
            api_jbuf_kv_int(&jb, "size", (int64_t)st.st_size);
        }
        api_jbuf_kv_str(&jb, "filename", api_basename(file_path));
        api_jbuf_kv_str(&jb, "content_type", content_type ? content_type : api_guess_mime(file_path));
    } else {
        size_t text_len = 0U;
        char *text = api_read_stdin_all(VAPI_MAX_PAYLOAD_LEN - 1024U, false, &text_len);
        if (!text) {
            fprintf(stderr, "termux-share: failed reading stdin\n");
            api_jbuf_free(&jb);
            return API_EXIT_ERR;
        }
        api_jbuf_kv_str_n(&jb, "text", text, text_len);
        api_jbuf_kv_str(&jb, "content_type", content_type ? content_type : "text/plain");
        free(text);
    }
    api_jbuf_obj_end(&jb);
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "termux-share: request payload too large\n");
        if (send_fd >= 0) close(send_fd);
        api_jbuf_free(&jb);
        return API_EXIT_ERR;
    }

    struct api_call_opts opts;
    api_call_opts_init(&opts, "termux-share");
    opts.timeout_ms = VAPI_ACTION_TIMEOUT_MS;
    opts.send_fd = send_fd;

    struct api_response resp;
    int rc = api_call(&opts, "ui.share", jb.buf, &resp);
    if (send_fd >= 0) close(send_fd);
    api_response_free(&resp);
    api_jbuf_free(&jb);
    return rc;
}

static int t_clipboard_get(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) {
        printf("Usage: termux-clipboard-get\n");
        return API_EXIT_OK;
    }
    if (argc > 1) {
        fprintf(stderr, "termux-clipboard-get: unexpected argument: %s\n", argv[1]);
        return API_EXIT_USAGE;
    }
    struct api_call_opts opts;
    api_call_opts_init(&opts, "termux-clipboard-get");
    struct api_response resp;
    int rc = api_call(&opts, "ui.clipboard.get", "{}", &resp);
    if (rc == API_EXIT_OK) {
        if (api_print_clipboard_text(&resp) != 0) rc = API_EXIT_ERR;
    }
    api_response_free(&resp);
    return rc;
}

static int t_clipboard_set(int argc, char **argv) {
    int text_start = 1;
    if (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) {
        printf("Usage: termux-clipboard-set [text...]\n");
        return API_EXIT_OK;
    }
    if (argc >= 2 && strcmp(argv[1], "--") == 0) {
        text_start = 2;
    }

    size_t text_len = 0U;
    char *text = (text_start < argc)
        ? api_join_args(argc, argv, text_start, &text_len)
        : api_read_stdin_all(VAPI_MAX_PAYLOAD_LEN - 1024U, false, &text_len);
    if (!text) {
        fprintf(stderr, "termux-clipboard-set: failed reading input\n");
        return API_EXIT_ERR;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, VAPI_MAX_PAYLOAD_LEN);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str_n(&jb, "text", text, text_len);
    api_jbuf_obj_end(&jb);
    free(text);

    int rc = API_EXIT_ERR;
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "termux-clipboard-set: request payload too large\n");
    } else {
        rc = termux_call_simple("termux-clipboard-set", "ui.clipboard.set", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    }
    api_jbuf_free(&jb);
    return rc;
}

static int t_fingerprint(int argc, char **argv) {
    const char *title = NULL, *subtitle = NULL, *description = NULL;
    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-fingerprint [-t title] [-s subtitle] [-d description]\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-t") == 0 && i + 1 < argc) { title = argv[++i]; }
        else if (strcmp(a, "-s") == 0 && i + 1 < argc) { subtitle = argv[++i]; }
        else if (strcmp(a, "-d") == 0 && i + 1 < argc) { description = argv[++i]; }
        else {
            fprintf(stderr, "termux-fingerprint: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        }
    }
    struct api_jbuf jb;
    api_jbuf_init(&jb, 1024U);
    api_jbuf_obj_begin(&jb);
    if (title) api_jbuf_kv_str(&jb, "title", title);
    if (subtitle) api_jbuf_kv_str(&jb, "subtitle", subtitle);
    if (description) api_jbuf_kv_str(&jb, "description", description);
    api_jbuf_obj_end(&jb);
    int rc = termux_call_simple("termux-fingerprint", "ui.biometric", jb.buf, VAPI_ACTION_TIMEOUT_MS, false);
    api_jbuf_free(&jb);
    return rc;
}

static int t_location(int argc, char **argv) {
    const char *provider = "gps";
    const char *request = "once";

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-location [-p gps|network|passive] [-r once|last|updates]\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-p") == 0 && i + 1 < argc) { provider = argv[++i]; }
        else if (strcmp(a, "-r") == 0 && i + 1 < argc) { request = argv[++i]; }
        else {
            fprintf(stderr, "termux-location: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 256U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str(&jb, "provider", provider);
    api_jbuf_kv_str(&jb, "request", request);
    api_jbuf_obj_end(&jb);

    if (strcmp(request, "updates") != 0) {
        int rc = termux_call_simple("termux-location", "location.get", jb.buf, VAPI_ACTION_TIMEOUT_MS, false);
        api_jbuf_free(&jb);
        return rc;
    }

    struct termux_stream_ctx sctx = { .limit = 0, .seen = 0 };
    struct api_call_opts opts;
    api_call_opts_init(&opts, "termux-location");
    opts.timeout_ms = VAPI_ACTION_TIMEOUT_MS;
    opts.stream = true;
    opts.on_event = termux_on_event;
    opts.on_event_ctx = &sctx;

    struct api_response resp;
    int rc = api_call(&opts, "location.watch", jb.buf, &resp);
    if (rc == API_EXIT_OK && !resp.stopped_by_cb && sctx.seen == 0) {
        if (api_print_response_data(&resp, false, true) != 0) rc = API_EXIT_ERR;
    }
    api_response_free(&resp);
    api_jbuf_free(&jb);
    return rc;
}

static int t_camera_photo(int argc, char **argv) {
    const char *camera_id = NULL;
    const char *out_path = NULL;

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-camera-photo [-c camera-id] <output-file>\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-c") == 0 && i + 1 < argc) {
            camera_id = argv[++i];
        } else if (a[0] == '-' && a[1] != '\0') {
            fprintf(stderr, "termux-camera-photo: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        } else if (!out_path) {
            out_path = a;
        } else {
            fprintf(stderr, "termux-camera-photo: unexpected argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    if (!out_path || out_path[0] == '\0') {
        fprintf(stderr, "Usage: termux-camera-photo [-c camera-id] <output-file>\n");
        return API_EXIT_USAGE;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 128U);
    api_jbuf_obj_begin(&jb);
    if (camera_id) api_jbuf_kv_str(&jb, "camera_id", camera_id);
    api_jbuf_obj_end(&jb);
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "termux-camera-photo: invalid parameters\n");
        api_jbuf_free(&jb);
        return API_EXIT_ERR;
    }

    struct api_call_opts opts;
    api_call_opts_init(&opts, "termux-camera-photo");
    opts.timeout_ms = VAPI_ACTION_TIMEOUT_MS;
    opts.want_fd = true;

    struct api_response resp;
    int rc = api_call(&opts, "camera.photo", jb.buf, &resp);
    if (rc == API_EXIT_OK) {
        if (resp.recv_fd < 0 || (resp.flags & VAPI_FLAG_HAS_FD) == 0U) {
            fprintf(stderr, "termux-camera-photo: server did not deliver photo file descriptor\n");
            rc = API_EXIT_ERR;
        } else if (api_copy_fd_to_path(resp.recv_fd, out_path, "termux-camera-photo") != 0) {
            rc = API_EXIT_ERR;
        }
    }
    api_response_free(&resp);
    api_jbuf_free(&jb);
    return rc;
}

static int t_ir_transmit(int argc, char **argv) {
    int64_t frequency = -1;
    const char *pattern = NULL;

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            printf("Usage: termux-infrared-transmit -f <frequency> <pattern>\n");
            return API_EXIT_OK;
        }
        if (strcmp(a, "-f") == 0 && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &frequency) || frequency <= 0) {
                fprintf(stderr, "termux-infrared-transmit: invalid frequency: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
        } else if (a[0] == '-' && a[1] != '\0') {
            fprintf(stderr, "termux-infrared-transmit: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        } else if (!pattern) {
            pattern = a;
        } else {
            fprintf(stderr, "termux-infrared-transmit: unexpected argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    if (frequency <= 0 || !pattern) {
        fprintf(stderr, "Usage: termux-infrared-transmit -f <frequency> <pattern>\n");
        return API_EXIT_USAGE;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, VAPI_MAX_PAYLOAD_LEN);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_int(&jb, "frequency", frequency);
    if (!api_jbuf_add_csv_ints(&jb, "pattern", pattern)) {
        fprintf(stderr, "termux-infrared-transmit: invalid pattern: %s\n", pattern);
        api_jbuf_free(&jb);
        return API_EXIT_USAGE;
    }
    api_jbuf_obj_end(&jb);
    int rc = termux_call_simple("termux-infrared-transmit", "ir.transmit", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int t_open_url(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) {
        printf("Usage: termux-open-url <url>\n");
        return API_EXIT_OK;
    }

    char *stdin_url = NULL;
    const char *url = NULL;
    if (argc == 2) {
        url = argv[1];
    } else if (argc == 1 && !isatty(STDIN_FILENO)) {
        size_t ulen = 0U;
        stdin_url = api_read_stdin_all(4096U, true, &ulen);
        if (stdin_url && ulen > 0U) url = stdin_url;
    }

    if (!url || url[0] == '\0') {
        free(stdin_url);
        fprintf(stderr, "Usage: termux-open-url <url>\n");
        return API_EXIT_USAGE;
    }

    const char *xdg = getenv("ORONIX_XDG_OPEN");
    if (!xdg || xdg[0] == '\0') {
        xdg = "/run/user/0/bin/xdg-open";
    }
    if (access(xdg, X_OK) == 0) {
        char *exec_argv[3];
        exec_argv[0] = (char *)xdg;
        exec_argv[1] = (char *)url;
        exec_argv[2] = NULL;
        execv(xdg, exec_argv);
        int err = errno;
        fprintf(stderr, "termux-open-url: execv(%s) failed: %s\n", xdg, strerror(err));
        free(stdin_url);
        return (err == ENOENT) ? 127 : 126;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 8192U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str(&jb, "action", "view");
    api_jbuf_kv_str(&jb, "url", url);
    api_jbuf_kv_str(&jb, "text", url);
    api_jbuf_kv_str(&jb, "content_type", "text/uri-list");
    api_jbuf_obj_end(&jb);
    free(stdin_url);

    int rc = API_EXIT_ERR;
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "termux-open-url: URL too large\n");
    } else {
        rc = termux_call_simple("termux-open-url", "ui.share", jb.buf, VAPI_ACTION_TIMEOUT_MS, true);
    }
    api_jbuf_free(&jb);
    return rc;
}

int oronix_termux_compat_dispatch(const char *applet, int argc, char **argv) {
    if (!applet || applet[0] == '\0') {
        fprintf(stderr, "termux-api: missing applet name\n");
        return API_EXIT_USAGE;
    }
    if (strcmp(applet, "termux-battery-status") == 0) {
        return t_noarg(applet, "device.battery", argc, argv);
    }
    if (strcmp(applet, "termux-brightness") == 0) return t_brightness(argc, argv);
    if (strcmp(applet, "termux-volume") == 0) return t_volume(argc, argv);
    if (strcmp(applet, "termux-vibrate") == 0) return t_vibrate(argc, argv);
    if (strcmp(applet, "termux-torch") == 0) return t_torch(argc, argv);
    if (strcmp(applet, "termux-tts-speak") == 0) return t_tts_speak(argc, argv);
    if (strcmp(applet, "termux-sensor") == 0) return t_sensor(argc, argv);
    if (strcmp(applet, "termux-toast") == 0) return t_toast(argc, argv);
    if (strcmp(applet, "termux-notification") == 0) return t_notification(argc, argv);
    if (strcmp(applet, "termux-notification-remove") == 0) return t_notification_remove(argc, argv);
    if (strcmp(applet, "termux-notification-list") == 0) {
        return t_noarg_array(applet, "ui.notify.list", "notifications", argc, argv);
    }
    if (strcmp(applet, "termux-dialog") == 0) return t_dialog(argc, argv);
    if (strcmp(applet, "termux-share") == 0) return t_share(argc, argv);
    if (strcmp(applet, "termux-clipboard-get") == 0) return t_clipboard_get(argc, argv);
    if (strcmp(applet, "termux-clipboard-set") == 0) return t_clipboard_set(argc, argv);
    if (strcmp(applet, "termux-fingerprint") == 0) return t_fingerprint(argc, argv);
    if (strcmp(applet, "termux-location") == 0) return t_location(argc, argv);
    if (strcmp(applet, "termux-wifi-connectioninfo") == 0) {
        return t_noarg(applet, "wifi.info", argc, argv);
    }
    if (strcmp(applet, "termux-wifi-scaninfo") == 0) {
        return t_noarg_array(applet, "wifi.scan", "results", argc, argv);
    }
    if (strcmp(applet, "termux-camera-info") == 0) {
        return t_noarg_array(applet, "camera.info", "cameras", argc, argv);
    }
    if (strcmp(applet, "termux-camera-photo") == 0) return t_camera_photo(argc, argv);
    if (strcmp(applet, "termux-infrared-frequencies") == 0) {
        return t_noarg_array(applet, "ir.frequencies", "frequencies", argc, argv);
    }
    if (strcmp(applet, "termux-infrared-transmit") == 0) return t_ir_transmit(argc, argv);
    if (strcmp(applet, "termux-open-url") == 0) return t_open_url(argc, argv);

    fprintf(stderr, "%s: unsupported compat applet\n", applet);
    return API_EXIT_USAGE;
}
