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

struct cli_globals {
    const char *sock_path;
    uint32_t timeout_ms;
    bool timeout_explicit;
    bool raw;
    bool plain;
};

struct stream_print_ctx {
    bool raw;
    int64_t limit;
    int64_t seen;
};

static int on_stream_event(const struct api_event *ev, void *userdata) {
    struct stream_print_ctx *ctx = (struct stream_print_ctx *)userdata;
    if (ctx->raw) {
        if (ev->payload && ev->payload_len > 0U) {
            if (fwrite(ev->payload, 1U, ev->payload_len, stdout) != ev->payload_len) {
                return 1;
            }
            if (ev->payload[ev->payload_len - 1U] != '\n') {
                fputc('\n', stdout);
            }
            fflush(stdout);
        }
        if (ev->event_type == (int32_t)VAPI_EVENT_DATA) {
            ctx->seen++;
            if (ctx->limit > 0 && ctx->seen >= ctx->limit) return 1;
        }
        return 0;
    }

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

static bool parse_global_opt(struct cli_globals *g, int argc, char **argv, int *idx, int *err_rc) {
    const char *arg = argv[*idx];
    if (strcmp(arg, "--sock") == 0) {
        if (*idx + 1 >= argc) {
            fprintf(stderr, "oronix-api: --sock requires a path argument\n");
            *err_rc = API_EXIT_USAGE;
            return true;
        }
        g->sock_path = argv[++(*idx)];
        return true;
    }
    if (strncmp(arg, "--sock=", 7) == 0) {
        g->sock_path = arg + 7;
        return true;
    }
    if (strcmp(arg, "--timeout") == 0 || strncmp(arg, "--timeout=", 10) == 0) {
        const char *val = NULL;
        if (strcmp(arg, "--timeout") == 0) {
            if (*idx + 1 >= argc) {
                fprintf(stderr, "oronix-api: --timeout requires milliseconds\n");
                *err_rc = API_EXIT_USAGE;
                return true;
            }
            val = argv[++(*idx)];
        } else {
            val = arg + 10;
        }
        int64_t ms = 0;
        if (!api_parse_int64(val, &ms) || ms < 0 || ms > 3600000) {
            fprintf(stderr, "oronix-api: invalid --timeout value: %s\n", val);
            *err_rc = API_EXIT_USAGE;
            return true;
        }
        g->timeout_ms = (uint32_t)ms;
        g->timeout_explicit = true;
        return true;
    }
    if (strcmp(arg, "--raw") == 0) {
        g->raw = true;
        return true;
    }
    if (strcmp(arg, "--plain") == 0) {
        g->plain = true;
        return true;
    }
    return false;
}

static void print_usage(FILE *out) {
    fprintf(out,
        "Usage: oronix-api [global-options] <subcommand> [options]\n"
        "\n"
        "Global options:\n"
        "  --sock <path>       Override API socket (default: $ORONIX_API_SOCK or %s)\n"
        "  --timeout <ms>      Request/idle timeout in milliseconds (0 = unlimited)\n"
        "  --raw               Print raw JSON response/event envelopes\n"
        "  --plain             Plain text output where applicable (e.g. clipboard-get)\n"
        "  -h, --help          Show this help\n"
        "  -V, --version       Show version\n"
        "\n"
        "Subcommands:\n"
        "  status              Query companion bridge status (system.status)\n"
        "  caps                Query domain policies & capabilities (system.caps)\n"
        "  device-info         Device model & OS information (device.info)\n"
        "  battery             Battery status & level (device.battery)\n"
        "  brightness          Get or set screen brightness [<0-255>|auto]\n"
        "  volume              Get or set stream volume [<stream> [<level>]]\n"
        "  vibrate             Vibrate device [-d ms] [-f]\n"
        "  torch               Toggle flashlight <on|off>\n"
        "  tts                 Text-to-speech [-e -l -n -v -p -r -s] [text...]\n"
        "  sensor              List or stream sensors [-l|-s csv|-a] [-n count] [-d ms]\n"
        "  toast               Show toast [-s] [-g top|middle|bottom] [-b bg] [-c fg] [text...]\n"
        "  notify              Notifications: post [opts] | remove <id> | list\n"
        "  dialog              Interactive dialog [widget] [-t title] [-i hint] [-v csv] ...\n"
        "  share               Share file (--file path) or text/stdin [-a send|view|edit]\n"
        "  clipboard-get       Read clipboard contents\n"
        "  clipboard-set       Set clipboard contents [text... | stdin]\n"
        "  biometric           Biometric prompt [-t title] [-s subtitle] [-d desc]\n"
        "  location            Get or watch location [-p provider] [-r once|last|updates] [-w]\n"
        "  network-info        Active network capabilities & addresses\n"
        "  wifi-info           Current Wi-Fi connection info\n"
        "  wifi-scan           Wi-Fi scan results\n"
        "  camera-info         Camera characteristics\n"
        "  camera-photo        Capture JPEG [-c id] [-o path|-] [--quality 1-100]\n"
        "  bt-status           Bluetooth adapter status & paired devices\n"
        "  bt-scan             Scan Bluetooth LE devices [-d ms] [--stream]\n"
        "  nfc-status          NFC adapter status\n"
        "  ir-frequencies      Supported Consumer IR carrier frequency ranges\n"
        "  ir-transmit         Transmit IR pattern -f <hz> <pattern_csv>\n"
        "  list-applets        List all supported multi-call applet names\n",
        VAPI_DEFAULT_GUEST_SOCK);
}

static void init_call_opts(
        struct api_call_opts *opts,
        const struct cli_globals *g,
        uint32_t default_timeout_ms) {
    api_call_opts_init(opts, "oronix-api");
    opts->sock_path = g->sock_path;
    opts->timeout_ms = g->timeout_explicit ? g->timeout_ms : default_timeout_ms;
    opts->timeout_explicit = g->timeout_explicit;
}

static int run_simple_call(
        const struct cli_globals *g,
        const char *method,
        const char *params_json,
        uint32_t default_timeout_ms,
        bool quiet_empty) {
    struct api_call_opts opts;
    init_call_opts(&opts, g, default_timeout_ms);

    struct api_response resp;
    int rc = api_call(&opts, method, params_json, &resp);
    if (rc == API_EXIT_OK) {
        if (g->plain && !g->raw) {
            struct api_json_val dv;
            if (resp.payload && api_json_find_field(resp.payload, resp.payload_len, "data", &dv) &&
                dv.type == API_JSON_STRING) {
                char *s = (char *)malloc(dv.len + 1U);
                size_t slen = 0U;
                if (s && api_json_unescape_string(dv.ptr, dv.len, s, dv.len + 1U, &slen)) {
                    if (slen > 0U && fwrite(s, 1U, slen, stdout) != slen) rc = API_EXIT_ERR;
                    else if (slen == 0U || s[slen - 1U] != '\n') fputc('\n', stdout);
                    free(s);
                    api_response_free(&resp);
                    return rc;
                }
                free(s);
            }
        }
        if (api_print_response_data(&resp, g->raw, quiet_empty) != 0) {
            rc = API_EXIT_ERR;
        }
    }
    api_response_free(&resp);
    return rc;
}

static int cmd_noarg(struct cli_globals *g, const char *method, int argc, char **argv) {
    int err_rc = 0;
    for (int i = 0; i < argc; i++) {
        if (strcmp(argv[i], "-h") == 0 || strcmp(argv[i], "--help") == 0) {
            print_usage(stdout);
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        fprintf(stderr, "oronix-api: unexpected argument for %s: %s\n", method, argv[i]);
        return API_EXIT_USAGE;
    }
    return run_simple_call(g, method, "{}", VAPI_DEFAULT_TIMEOUT_MS, false);
}

static int cmd_brightness(struct cli_globals *g, int argc, char **argv) {
    bool set_auto = false;
    bool has_level = false;
    int64_t level = 0;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout, "Usage: oronix-api brightness [--auto | <0-255>]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if (strcmp(a, "--auto") == 0 || strcmp(a, "auto") == 0) {
            set_auto = true;
        } else if (strcmp(a, "--get") == 0) {
            continue;
        } else if (!has_level && api_parse_int64(a, &level) && level >= 0 && level <= 255) {
            has_level = true;
        } else {
            fprintf(stderr, "oronix-api brightness: expected 'auto' or integer 0..255, got: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    if (set_auto && has_level) {
        fprintf(stderr, "oronix-api brightness: cannot specify both auto and numeric level\n");
        return API_EXIT_USAGE;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 256U);
    api_jbuf_obj_begin(&jb);
    if (set_auto) {
        api_jbuf_kv_bool(&jb, "auto", true);
    } else if (has_level) {
        api_jbuf_kv_int(&jb, "brightness", level);
        api_jbuf_kv_bool(&jb, "auto", false);
    }
    api_jbuf_obj_end(&jb);
    int rc = run_simple_call(g, "device.brightness", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, false);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_volume(struct cli_globals *g, int argc, char **argv) {
    const char *stream = NULL;
    bool has_vol = false;
    int64_t vol = 0;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout, "Usage: oronix-api volume [<stream> [<volume>]]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if (strcmp(a, "--stream") == 0 && i + 1 < argc) {
            stream = argv[++i];
        } else if ((strcmp(a, "--volume") == 0 || strcmp(a, "--level") == 0) && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &vol) || vol < 0 || vol > 1000) {
                fprintf(stderr, "oronix-api volume: invalid volume level: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
            has_vol = true;
        } else if (a[0] == '-') {
            fprintf(stderr, "oronix-api volume: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        } else if (!stream) {
            stream = a;
        } else if (!has_vol) {
            if (!api_parse_int64(a, &vol) || vol < 0 || vol > 1000) {
                fprintf(stderr, "oronix-api volume: invalid volume level: %s\n", a);
                return API_EXIT_USAGE;
            }
            has_vol = true;
        } else {
            fprintf(stderr, "oronix-api volume: unexpected argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    if (has_vol && !stream) {
        fprintf(stderr, "oronix-api volume: --volume requires a stream name\n");
        return API_EXIT_USAGE;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 256U);
    api_jbuf_obj_begin(&jb);
    if (stream) api_jbuf_kv_str(&jb, "stream", stream);
    if (has_vol) api_jbuf_kv_int(&jb, "volume", vol);
    api_jbuf_obj_end(&jb);
    int rc = run_simple_call(g, "device.volume", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, false);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_vibrate(struct cli_globals *g, int argc, char **argv) {
    int64_t duration_ms = 1000;
    bool force = false;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout, "Usage: oronix-api vibrate [-d|--duration <ms>] [-f|--force]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if (strcmp(a, "-d") == 0 || strcmp(a, "--duration") == 0) {
            if (i + 1 >= argc || !api_parse_int64(argv[i + 1], &duration_ms) ||
                duration_ms <= 0 || duration_ms > 60000) {
                fprintf(stderr, "oronix-api vibrate: invalid duration (1..60000 ms)\n");
                return API_EXIT_USAGE;
            }
            i++;
        } else if (strcmp(a, "-f") == 0 || strcmp(a, "--force") == 0) {
            force = true;
        } else {
            fprintf(stderr, "oronix-api vibrate: unknown argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 256U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_int(&jb, "duration_ms", duration_ms);
    api_jbuf_kv_bool(&jb, "force", force);
    api_jbuf_obj_end(&jb);
    int rc = run_simple_call(g, "device.vibrate", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_torch(struct cli_globals *g, int argc, char **argv) {
    bool has_state = false;
    bool enabled = false;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout, "Usage: oronix-api torch <on|off>\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if (!has_state && (strcmp(a, "on") == 0 || strcmp(a, "true") == 0 || strcmp(a, "1") == 0)) {
            enabled = true;
            has_state = true;
        } else if (!has_state && (strcmp(a, "off") == 0 || strcmp(a, "false") == 0 || strcmp(a, "0") == 0)) {
            enabled = false;
            has_state = true;
        } else {
            fprintf(stderr, "oronix-api torch: expected 'on' or 'off', got: %s\n", a);
            return API_EXIT_USAGE;
        }
    }
    if (!has_state) {
        fprintf(stderr, "oronix-api torch: missing <on|off> argument\n");
        return API_EXIT_USAGE;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 128U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_bool(&jb, "enabled", enabled);
    api_jbuf_obj_end(&jb);
    int rc = run_simple_call(g, "device.torch", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_tts(struct cli_globals *g, int argc, char **argv) {
    const char *engine = NULL;
    const char *language = NULL;
    const char *region = NULL;
    const char *variant = NULL;
    const char *stream = NULL;
    bool has_pitch = false, has_rate = false;
    double pitch = 1.0, rate = 1.0;
    int text_start = argc;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "--") == 0) {
            text_start = i + 1;
            break;
        }
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout,
                "Usage: oronix-api tts [-e engine] [-l lang] [-n region] [-v variant] "
                "[-p pitch] [-r rate] [-s stream] [text...]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if ((strcmp(a, "-e") == 0 || strcmp(a, "--engine") == 0) && i + 1 < argc) {
            engine = argv[++i];
        } else if ((strcmp(a, "-l") == 0 || strcmp(a, "--language") == 0) && i + 1 < argc) {
            language = argv[++i];
        } else if ((strcmp(a, "-n") == 0 || strcmp(a, "--region") == 0) && i + 1 < argc) {
            region = argv[++i];
        } else if ((strcmp(a, "-v") == 0 || strcmp(a, "--variant") == 0) && i + 1 < argc) {
            variant = argv[++i];
        } else if ((strcmp(a, "-s") == 0 || strcmp(a, "--stream") == 0) && i + 1 < argc) {
            stream = argv[++i];
        } else if ((strcmp(a, "-p") == 0 || strcmp(a, "--pitch") == 0) && i + 1 < argc) {
            if (!api_parse_double(argv[++i], &pitch) || pitch <= 0.0) {
                fprintf(stderr, "oronix-api tts: invalid pitch: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
            has_pitch = true;
        } else if ((strcmp(a, "-r") == 0 || strcmp(a, "--rate") == 0) && i + 1 < argc) {
            if (!api_parse_double(argv[++i], &rate) || rate <= 0.0) {
                fprintf(stderr, "oronix-api tts: invalid rate: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
            has_rate = true;
        } else if (a[0] == '-' && a[1] != '\0') {
            fprintf(stderr, "oronix-api tts: unknown option: %s\n", a);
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
        fprintf(stderr, "oronix-api tts: failed reading text\n");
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

    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "oronix-api tts: text too large\n");
        api_jbuf_free(&jb);
        return API_EXIT_ERR;
    }
    int rc = run_simple_call(g, "device.tts", jb.buf, VAPI_ACTION_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_sensor(struct cli_globals *g, int argc, char **argv) {
    bool list_mode = false;
    bool all_sensors = false;
    const char *sensors_csv = NULL;
    int64_t limit = 0;
    int64_t delay_ms = -1;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout,
                "Usage: oronix-api sensor [-l|--list] [-s|--sensors <csv>] [-a|--all] "
                "[-n|--limit <count>] [-d|--delay <ms>]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if (strcmp(a, "-l") == 0 || strcmp(a, "--list") == 0) {
            list_mode = true;
        } else if (strcmp(a, "-a") == 0 || strcmp(a, "--all") == 0) {
            all_sensors = true;
        } else if ((strcmp(a, "-s") == 0 || strcmp(a, "--sensors") == 0) && i + 1 < argc) {
            sensors_csv = argv[++i];
        } else if ((strcmp(a, "-n") == 0 || strcmp(a, "--limit") == 0) && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &limit) || limit < 0) {
                fprintf(stderr, "oronix-api sensor: invalid limit: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
        } else if ((strcmp(a, "-d") == 0 || strcmp(a, "--delay") == 0) && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &delay_ms) || delay_ms < 0) {
                fprintf(stderr, "oronix-api sensor: invalid delay: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
        } else {
            fprintf(stderr, "oronix-api sensor: unknown argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    if (list_mode || (!sensors_csv && !all_sensors)) {
        return run_simple_call(g, "device.sensor.list", "{}", VAPI_DEFAULT_TIMEOUT_MS, false);
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 4096U);
    api_jbuf_obj_begin(&jb);
    if (all_sensors) {
        api_jbuf_kv_bool(&jb, "all", true);
    } else if (sensors_csv) {
        api_jbuf_add_csv_strings(&jb, "sensors", sensors_csv);
    }
    if (limit > 0) api_jbuf_kv_int(&jb, "limit", limit);
    if (delay_ms >= 0) api_jbuf_kv_int(&jb, "delay_ms", delay_ms);
    api_jbuf_obj_end(&jb);

    struct stream_print_ctx sctx = { .raw = g->raw, .limit = limit, .seen = 0 };
    struct api_call_opts opts;
    init_call_opts(&opts, g, VAPI_DEFAULT_TIMEOUT_MS);
    opts.stream = true;
    opts.on_event = on_stream_event;
    opts.on_event_ctx = &sctx;

    struct api_response resp;
    int rc = api_call(&opts, "device.sensor.stream", jb.buf, &resp);
    if (rc == API_EXIT_OK && !resp.stopped_by_cb) {
        if (g->raw || sctx.seen == 0) {
            if (api_print_response_data(&resp, g->raw, sctx.seen > 0) != 0) rc = API_EXIT_ERR;
        }
    }
    api_response_free(&resp);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_toast(struct cli_globals *g, int argc, char **argv) {
    bool is_short = false;
    const char *gravity = NULL;
    const char *bg = NULL;
    const char *fg = NULL;
    int text_start = argc;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "--") == 0) {
            text_start = i + 1;
            break;
        }
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout,
                "Usage: oronix-api toast [-s|--short] [-g|--gravity top|middle|bottom] "
                "[-b|--bg color] [-c|--color color] [text...]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if (strcmp(a, "-s") == 0 || strcmp(a, "--short") == 0) {
            is_short = true;
        } else if ((strcmp(a, "-g") == 0 || strcmp(a, "--gravity") == 0) && i + 1 < argc) {
            gravity = argv[++i];
        } else if ((strcmp(a, "-b") == 0 || strcmp(a, "--bg") == 0) && i + 1 < argc) {
            bg = argv[++i];
        } else if ((strcmp(a, "-c") == 0 || strcmp(a, "--color") == 0) && i + 1 < argc) {
            fg = argv[++i];
        } else if (a[0] == '-' && a[1] != '\0') {
            fprintf(stderr, "oronix-api toast: unknown option: %s\n", a);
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
        fprintf(stderr, "oronix-api toast: failed reading text\n");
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
        fprintf(stderr, "oronix-api toast: request payload too large\n");
    } else {
        rc = run_simple_call(g, "ui.toast", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    }
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_notify(struct cli_globals *g, int argc, char **argv) {
    int lead = 0;
    int lead_err = 0;
    while (lead < argc && parse_global_opt(g, argc, argv, &lead, &lead_err)) {
        if (lead_err != 0) return lead_err;
        lead++;
    }
    argc -= lead;
    argv += lead;

    if (argc == 0 || strcmp(argv[0], "-h") == 0 || strcmp(argv[0], "--help") == 0) {
        fprintf(stdout,
            "Usage:\n"
            "  oronix-api notify post [-t title] [-c content] [-i id] [--priority p] [--ongoing] [--button1 txt]\n"
            "  oronix-api notify remove <id>\n"
            "  oronix-api notify list\n");
        return (argc > 0) ? API_EXIT_OK : API_EXIT_USAGE;
    }

    if (strcmp(argv[0], "list") == 0) {
        return cmd_noarg(g, "ui.notify.list", argc - 1, argv + 1);
    }

    if (strcmp(argv[0], "remove") == 0) {
        const char *id = NULL;
        int err_rc = 0;
        for (int i = 1; i < argc; i++) {
            const char *a = argv[i];
            if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
                if (err_rc != 0) return err_rc;
                continue;
            }
            if ((strcmp(a, "-i") == 0 || strcmp(a, "--id") == 0) && i + 1 < argc) {
                id = argv[++i];
            } else if (a[0] != '-' && !id) {
                id = a;
            } else {
                fprintf(stderr, "oronix-api notify remove: unexpected argument: %s\n", a);
                return API_EXIT_USAGE;
            }
        }
        if (!id || id[0] == '\0') {
            fprintf(stderr, "oronix-api notify remove: missing <id>\n");
            return API_EXIT_USAGE;
        }
        struct api_jbuf jb;
        api_jbuf_init(&jb, 512U);
        api_jbuf_obj_begin(&jb);
        api_jbuf_kv_str(&jb, "id", id);
        api_jbuf_obj_end(&jb);
        int rc = run_simple_call(g, "ui.notify.remove", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
        api_jbuf_free(&jb);
        return rc;
    }

    int start = (strcmp(argv[0], "post") == 0) ? 1 : 0;
    const char *title = NULL;
    const char *content = NULL;
    const char *id = NULL;
    const char *priority = NULL;
    const char *group = NULL;
    const char *action = NULL;
    const char *vibrate = NULL;
    const char *btn1 = NULL, *btn1_act = NULL;
    const char *btn2 = NULL, *btn2_act = NULL;
    const char *btn3 = NULL, *btn3_act = NULL;
    bool ongoing = false, alert_once = false, sound = false;
    int err_rc = 0;

    for (int i = start; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout,
                "Usage: oronix-api notify post [-t title] [-c content] [-i id] [--priority p] "
                "[--ongoing] [--alert-once] [--sound] [--button1 txt]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if ((strcmp(a, "-t") == 0 || strcmp(a, "--title") == 0) && i + 1 < argc) {
            title = argv[++i];
        } else if ((strcmp(a, "-c") == 0 || strcmp(a, "--content") == 0) && i + 1 < argc) {
            content = argv[++i];
        } else if ((strcmp(a, "-i") == 0 || strcmp(a, "--id") == 0) && i + 1 < argc) {
            id = argv[++i];
        } else if (strcmp(a, "--priority") == 0 && i + 1 < argc) {
            priority = argv[++i];
        } else if (strcmp(a, "--group") == 0 && i + 1 < argc) {
            group = argv[++i];
        } else if (strcmp(a, "--action") == 0 && i + 1 < argc) {
            action = argv[++i];
        } else if (strcmp(a, "--vibrate") == 0 && i + 1 < argc) {
            vibrate = argv[++i];
        } else if (strcmp(a, "--ongoing") == 0) {
            ongoing = true;
        } else if (strcmp(a, "--alert-once") == 0) {
            alert_once = true;
        } else if (strcmp(a, "--sound") == 0) {
            sound = true;
        } else if (strcmp(a, "--button1") == 0 && i + 1 < argc) {
            btn1 = argv[++i];
        } else if (strcmp(a, "--button1-action") == 0 && i + 1 < argc) {
            btn1_act = argv[++i];
        } else if (strcmp(a, "--button2") == 0 && i + 1 < argc) {
            btn2 = argv[++i];
        } else if (strcmp(a, "--button2-action") == 0 && i + 1 < argc) {
            btn2_act = argv[++i];
        } else if (strcmp(a, "--button3") == 0 && i + 1 < argc) {
            btn3 = argv[++i];
        } else if (strcmp(a, "--button3-action") == 0 && i + 1 < argc) {
            btn3_act = argv[++i];
        } else {
            fprintf(stderr, "oronix-api notify: unknown option: %s\n", a);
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
        fprintf(stderr, "oronix-api notify: request payload too large\n");
    } else {
        rc = run_simple_call(g, "ui.notify.post", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    }
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_dialog(struct cli_globals *g, int argc, char **argv) {
    const char *widget = "text";
    bool has_widget = false;
    const char *title = NULL;
    const char *hint = NULL;
    const char *values = NULL;
    const char *range = NULL;
    const char *format = NULL;
    bool multiline = false, number = false, password = false;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout,
                "Usage: oronix-api dialog [confirm|text|radio|checkbox|spinner|date|time|sheet|counter] "
                "[-t title] [-i hint] [-v csv] [-m] [-n] [-p] [-r range] [-d format]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if ((strcmp(a, "-t") == 0 || strcmp(a, "--title") == 0) && i + 1 < argc) {
            title = argv[++i];
        } else if ((strcmp(a, "-i") == 0 || strcmp(a, "--hint") == 0) && i + 1 < argc) {
            hint = argv[++i];
        } else if ((strcmp(a, "-v") == 0 || strcmp(a, "--values") == 0) && i + 1 < argc) {
            values = argv[++i];
        } else if ((strcmp(a, "-r") == 0 || strcmp(a, "--range") == 0) && i + 1 < argc) {
            range = argv[++i];
        } else if ((strcmp(a, "-d") == 0 || strcmp(a, "--format") == 0) && i + 1 < argc) {
            format = argv[++i];
        } else if (strcmp(a, "-m") == 0 || strcmp(a, "--multiline") == 0) {
            multiline = true;
        } else if (strcmp(a, "-n") == 0 || strcmp(a, "--number") == 0) {
            number = true;
        } else if (strcmp(a, "-p") == 0 || strcmp(a, "--password") == 0) {
            password = true;
        } else if (a[0] != '-' && !has_widget) {
            widget = a;
            has_widget = true;
        } else {
            fprintf(stderr, "oronix-api dialog: unknown argument: %s\n", a);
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
        fprintf(stderr, "oronix-api dialog: request payload too large\n");
    } else {
        rc = run_simple_call(g, "ui.dialog", jb.buf, VAPI_ACTION_TIMEOUT_MS, false);
    }
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_share(struct cli_globals *g, int argc, char **argv) {
    const char *action = "send";
    const char *content_type = NULL;
    const char *title = NULL;
    const char *file_path = NULL;
    bool default_receiver = false;
    int text_start = argc;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "--") == 0) {
            text_start = i + 1;
            break;
        }
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout,
                "Usage: oronix-api share [-a send|view|edit] [-c mime] [-t title] [-d] [--file <path> | text...]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if ((strcmp(a, "-a") == 0 || strcmp(a, "--action") == 0) && i + 1 < argc) {
            action = argv[++i];
        } else if ((strcmp(a, "-c") == 0 || strcmp(a, "--content-type") == 0) && i + 1 < argc) {
            content_type = argv[++i];
        } else if ((strcmp(a, "-t") == 0 || strcmp(a, "--title") == 0) && i + 1 < argc) {
            title = argv[++i];
        } else if ((strcmp(a, "-f") == 0 || strcmp(a, "--file") == 0) && i + 1 < argc) {
            file_path = argv[++i];
        } else if (strcmp(a, "-d") == 0 || strcmp(a, "--default") == 0) {
            default_receiver = true;
        } else if (a[0] == '-' && a[1] != '\0') {
            fprintf(stderr, "oronix-api share: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        } else {
            text_start = i;
            break;
        }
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
            fprintf(stderr, "oronix-api share: cannot open %s: %s\n", file_path, strerror(errno));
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
        char *text = (text_start < argc)
            ? api_join_args(argc, argv, text_start, &text_len)
            : api_read_stdin_all(VAPI_MAX_PAYLOAD_LEN - 1024U, false, &text_len);
        if (!text) {
            fprintf(stderr, "oronix-api share: failed reading text\n");
            api_jbuf_free(&jb);
            return API_EXIT_ERR;
        }
        api_jbuf_kv_str_n(&jb, "text", text, text_len);
        api_jbuf_kv_str(&jb, "content_type", content_type ? content_type : "text/plain");
        free(text);
    }
    api_jbuf_obj_end(&jb);
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "oronix-api share: request payload too large\n");
        if (send_fd >= 0) close(send_fd);
        api_jbuf_free(&jb);
        return API_EXIT_ERR;
    }

    struct api_call_opts opts;
    init_call_opts(&opts, g, VAPI_ACTION_TIMEOUT_MS);
    opts.send_fd = send_fd;

    struct api_response resp;
    int rc = api_call(&opts, "ui.share", jb.buf, &resp);
    if (send_fd >= 0) close(send_fd);
    if (rc == API_EXIT_OK) {
        if (api_print_response_data(&resp, g->raw, true) != 0) rc = API_EXIT_ERR;
    }
    api_response_free(&resp);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_clipboard_get(struct cli_globals *g, int argc, char **argv) {
    int err_rc = 0;
    for (int i = 0; i < argc; i++) {
        if (strcmp(argv[i], "-h") == 0 || strcmp(argv[i], "--help") == 0) {
            fprintf(stdout, "Usage: oronix-api clipboard-get [--plain|--raw]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        fprintf(stderr, "oronix-api clipboard-get: unexpected argument: %s\n", argv[i]);
        return API_EXIT_USAGE;
    }

    struct api_call_opts opts;
    init_call_opts(&opts, g, VAPI_DEFAULT_TIMEOUT_MS);
    struct api_response resp;
    int rc = api_call(&opts, "ui.clipboard.get", "{}", &resp);
    if (rc == API_EXIT_OK) {
        if (g->plain && !g->raw) {
            if (api_print_clipboard_text(&resp) != 0) rc = API_EXIT_ERR;
        } else {
            if (api_print_response_data(&resp, g->raw, false) != 0) rc = API_EXIT_ERR;
        }
    }
    api_response_free(&resp);
    return rc;
}

static int cmd_clipboard_set(struct cli_globals *g, int argc, char **argv) {
    int text_start = argc;
    int err_rc = 0;
    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "--") == 0) {
            text_start = i + 1;
            break;
        }
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout, "Usage: oronix-api clipboard-set [text...]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        text_start = i;
        break;
    }

    size_t text_len = 0U;
    char *text = (text_start < argc)
        ? api_join_args(argc, argv, text_start, &text_len)
        : api_read_stdin_all(VAPI_MAX_PAYLOAD_LEN - 1024U, false, &text_len);
    if (!text) {
        fprintf(stderr, "oronix-api clipboard-set: failed reading input\n");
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
        fprintf(stderr, "oronix-api clipboard-set: request payload too large\n");
    } else {
        rc = run_simple_call(g, "ui.clipboard.set", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    }
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_biometric(struct cli_globals *g, int argc, char **argv) {
    const char *title = NULL;
    const char *subtitle = NULL;
    const char *description = NULL;
    const char *negative = NULL;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout,
                "Usage: oronix-api biometric [-t title] [-s subtitle] [-d description] [-n negative]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if ((strcmp(a, "-t") == 0 || strcmp(a, "--title") == 0) && i + 1 < argc) {
            title = argv[++i];
        } else if ((strcmp(a, "-s") == 0 || strcmp(a, "--subtitle") == 0) && i + 1 < argc) {
            subtitle = argv[++i];
        } else if ((strcmp(a, "-d") == 0 || strcmp(a, "--description") == 0) && i + 1 < argc) {
            description = argv[++i];
        } else if ((strcmp(a, "-n") == 0 || strcmp(a, "--negative") == 0) && i + 1 < argc) {
            negative = argv[++i];
        } else {
            fprintf(stderr, "oronix-api biometric: unknown option: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 2048U);
    api_jbuf_obj_begin(&jb);
    if (title) api_jbuf_kv_str(&jb, "title", title);
    if (subtitle) api_jbuf_kv_str(&jb, "subtitle", subtitle);
    if (description) api_jbuf_kv_str(&jb, "description", description);
    if (negative) api_jbuf_kv_str(&jb, "negative_text", negative);
    api_jbuf_obj_end(&jb);
    int rc = run_simple_call(g, "ui.biometric", jb.buf, VAPI_ACTION_TIMEOUT_MS, false);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_location(struct cli_globals *g, int argc, char **argv) {
    const char *provider = "auto";
    const char *request = "once";
    bool watch = false;
    int64_t limit = 0;
    int64_t interval_ms = -1;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout,
                "Usage: oronix-api location [-p auto|gps|network|passive] "
                "[-r once|last|updates] [-w|--watch] [-n count] [-i min_time_ms]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if ((strcmp(a, "-p") == 0 || strcmp(a, "--provider") == 0) && i + 1 < argc) {
            provider = argv[++i];
        } else if ((strcmp(a, "-r") == 0 || strcmp(a, "--request") == 0) && i + 1 < argc) {
            request = argv[++i];
            if (strcmp(request, "updates") == 0) watch = true;
        } else if (strcmp(a, "-w") == 0 || strcmp(a, "--watch") == 0) {
            watch = true;
            request = "updates";
        } else if ((strcmp(a, "-n") == 0 || strcmp(a, "--limit") == 0 || strcmp(a, "--count") == 0) && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &limit) || limit < 0) {
                fprintf(stderr, "oronix-api location: invalid count/limit: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
        } else if ((strcmp(a, "-i") == 0 || strcmp(a, "--interval") == 0 || strcmp(a, "--min-time") == 0) && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &interval_ms) || interval_ms < 0) {
                fprintf(stderr, "oronix-api location: invalid interval: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
        } else {
            fprintf(stderr, "oronix-api location: unknown argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 512U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str(&jb, "provider", provider);
    api_jbuf_kv_str(&jb, "request", request);
    if (limit > 0) api_jbuf_kv_int(&jb, "count", limit);
    if (interval_ms >= 0) api_jbuf_kv_int(&jb, "min_time_ms", interval_ms);
    api_jbuf_obj_end(&jb);

    if (!watch) {
        int rc = run_simple_call(g, "location.get", jb.buf, VAPI_ACTION_TIMEOUT_MS, false);
        api_jbuf_free(&jb);
        return rc;
    }

    struct stream_print_ctx sctx = { .raw = g->raw, .limit = limit, .seen = 0 };
    struct api_call_opts opts;
    init_call_opts(&opts, g, VAPI_ACTION_TIMEOUT_MS);
    opts.stream = true;
    opts.on_event = on_stream_event;
    opts.on_event_ctx = &sctx;

    struct api_response resp;
    int rc = api_call(&opts, "location.watch", jb.buf, &resp);
    if (rc == API_EXIT_OK && !resp.stopped_by_cb) {
        if (g->raw || sctx.seen == 0) {
            if (api_print_response_data(&resp, g->raw, sctx.seen > 0) != 0) rc = API_EXIT_ERR;
        }
    }
    api_response_free(&resp);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_camera_photo(struct cli_globals *g, int argc, char **argv) {
    const char *camera_id = NULL;
    const char *out_path = NULL;
    const char *flash = NULL;
    int64_t quality = -1;
    int64_t width = -1;
    int64_t height = -1;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout,
                "Usage: oronix-api camera-photo [-c|--camera <id>] [-o|--output <path|->] "
                "[--width <px>] [--height <px>] [--quality <1-100>] [--flash off|on|auto]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if ((strcmp(a, "-c") == 0 || strcmp(a, "--camera") == 0) && i + 1 < argc) {
            camera_id = argv[++i];
        } else if ((strcmp(a, "-o") == 0 || strcmp(a, "--output") == 0) && i + 1 < argc) {
            out_path = argv[++i];
        } else if (strcmp(a, "--quality") == 0 && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &quality) || quality < 1 || quality > 100) {
                fprintf(stderr, "oronix-api camera-photo: invalid quality (1..100)\n");
                return API_EXIT_USAGE;
            }
        } else if (strcmp(a, "--width") == 0 && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &width) || width <= 0 || width > 32768) {
                fprintf(stderr, "oronix-api camera-photo: invalid width\n");
                return API_EXIT_USAGE;
            }
        } else if (strcmp(a, "--height") == 0 && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &height) || height <= 0 || height > 32768) {
                fprintf(stderr, "oronix-api camera-photo: invalid height\n");
                return API_EXIT_USAGE;
            }
        } else if (strcmp(a, "--flash") == 0 && i + 1 < argc) {
            flash = argv[++i];
        } else if (a[0] != '-' && !out_path) {
            out_path = a;
        } else {
            fprintf(stderr, "oronix-api camera-photo: unknown argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 512U);
    api_jbuf_obj_begin(&jb);
    if (camera_id) api_jbuf_kv_str(&jb, "camera_id", camera_id);
    if (quality > 0) api_jbuf_kv_int(&jb, "quality", quality);
    if (width > 0) api_jbuf_kv_int(&jb, "width", width);
    if (height > 0) api_jbuf_kv_int(&jb, "height", height);
    if (flash) api_jbuf_kv_str(&jb, "flash", flash);
    api_jbuf_obj_end(&jb);
    if (!api_jbuf_ok(&jb)) {
        fprintf(stderr, "oronix-api camera-photo: invalid parameters\n");
        api_jbuf_free(&jb);
        return API_EXIT_ERR;
    }

    struct api_call_opts opts;
    init_call_opts(&opts, g, VAPI_ACTION_TIMEOUT_MS);
    opts.want_fd = true;

    struct api_response resp;
    int rc = api_call(&opts, "camera.photo", jb.buf, &resp);
    if (rc == API_EXIT_OK) {
        if (resp.recv_fd < 0 || (resp.flags & VAPI_FLAG_HAS_FD) == 0U) {
            fprintf(stderr, "oronix-api camera-photo: server did not deliver photo file descriptor\n");
            rc = API_EXIT_ERR;
        } else if (api_copy_fd_to_path(resp.recv_fd, out_path, "oronix-api") != 0) {
            rc = API_EXIT_ERR;
        } else if (out_path != NULL && strcmp(out_path, "-") != 0) {
            if (api_print_response_data(&resp, g->raw, true) != 0) rc = API_EXIT_ERR;
        }
    }
    api_response_free(&resp);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_bt_scan(struct cli_globals *g, int argc, char **argv) {
    int64_t duration_ms = 5000;
    bool stream = false;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout, "Usage: oronix-api bt-scan [-d|--duration <ms>] [--stream]\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if ((strcmp(a, "-d") == 0 || strcmp(a, "--duration") == 0) && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &duration_ms) || duration_ms <= 0 || duration_ms > 60000) {
                fprintf(stderr, "oronix-api bt-scan: invalid duration (1..60000 ms)\n");
                return API_EXIT_USAGE;
            }
        } else if (strcmp(a, "--stream") == 0) {
            stream = true;
        } else {
            fprintf(stderr, "oronix-api bt-scan: unknown argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, 256U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_int(&jb, "duration_ms", duration_ms);
    api_jbuf_obj_end(&jb);

    struct stream_print_ctx sctx = { .raw = g->raw, .limit = 0, .seen = 0 };
    struct api_call_opts opts;
    uint32_t def_to = (uint32_t)duration_ms + VAPI_DEFAULT_TIMEOUT_MS;
    init_call_opts(&opts, g, def_to);
    opts.stream = stream;
    opts.on_event = on_stream_event;
    opts.on_event_ctx = &sctx;

    struct api_response resp;
    int rc = api_call(&opts, "bt.scan", jb.buf, &resp);
    if (rc == API_EXIT_OK && !resp.stopped_by_cb) {
        if (g->raw || sctx.seen == 0) {
            if (api_print_response_data(&resp, g->raw, sctx.seen > 0) != 0) rc = API_EXIT_ERR;
        }
    }
    api_response_free(&resp);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_ir_transmit(struct cli_globals *g, int argc, char **argv) {
    int64_t frequency = -1;
    const char *pattern = NULL;
    int err_rc = 0;

    for (int i = 0; i < argc; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            fprintf(stdout, "Usage: oronix-api ir-transmit -f|--frequency <hz> <pattern_csv>\n");
            return API_EXIT_OK;
        }
        if (parse_global_opt(g, argc, argv, &i, &err_rc)) {
            if (err_rc != 0) return err_rc;
            continue;
        }
        if ((strcmp(a, "-f") == 0 || strcmp(a, "--frequency") == 0) && i + 1 < argc) {
            if (!api_parse_int64(argv[++i], &frequency) || frequency <= 0) {
                fprintf(stderr, "oronix-api ir-transmit: invalid frequency: %s\n", argv[i]);
                return API_EXIT_USAGE;
            }
        } else if ((strcmp(a, "-p") == 0 || strcmp(a, "--pattern") == 0) && i + 1 < argc) {
            pattern = argv[++i];
        } else if (a[0] != '-' && !pattern) {
            pattern = a;
        } else {
            fprintf(stderr, "oronix-api ir-transmit: unknown argument: %s\n", a);
            return API_EXIT_USAGE;
        }
    }

    if (frequency <= 0 || !pattern) {
        fprintf(stderr, "oronix-api ir-transmit: requires -f <frequency> and <pattern>\n");
        return API_EXIT_USAGE;
    }

    struct api_jbuf jb;
    api_jbuf_init(&jb, VAPI_MAX_PAYLOAD_LEN);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_int(&jb, "frequency", frequency);
    if (!api_jbuf_add_csv_ints(&jb, "pattern", pattern)) {
        fprintf(stderr, "oronix-api ir-transmit: invalid pattern (expected comma-separated positive integers)\n");
        api_jbuf_free(&jb);
        return API_EXIT_USAGE;
    }
    api_jbuf_obj_end(&jb);
    int rc = run_simple_call(g, "ir.transmit", jb.buf, VAPI_DEFAULT_TIMEOUT_MS, true);
    api_jbuf_free(&jb);
    return rc;
}

static int cmd_list_applets(void) {
    printf("oronix-api\n");
    for (size_t i = 0; i < k_oronix_termux_applet_count; i++) {
        printf("%s\n", k_oronix_termux_applets[i]);
    }
    return API_EXIT_OK;
}

int oronix_api_main(int argc, char **argv) {
    struct cli_globals g;
    memset(&g, 0, sizeof(g));
    g.timeout_ms = VAPI_DEFAULT_TIMEOUT_MS;

    int idx = 1;
    int err_rc = 0;
    while (idx < argc) {
        const char *a = argv[idx];
        if (strcmp(a, "-h") == 0 || strcmp(a, "--help") == 0) {
            print_usage(stdout);
            return API_EXIT_OK;
        }
        if (strcmp(a, "-V") == 0 || strcmp(a, "--version") == 0) {
            printf("oronix-api %s (protocol v%u)\n", ORONIX_API_TOOLS_VERSION, VAPI_PROTO_VER);
            return API_EXIT_OK;
        }
        if (parse_global_opt(&g, argc, argv, &idx, &err_rc)) {
            if (err_rc != 0) return err_rc;
            idx++;
            continue;
        }
        if (a[0] == '-') {
            fprintf(stderr, "oronix-api: unknown option: %s\n", a);
            print_usage(stderr);
            return API_EXIT_USAGE;
        }
        break;
    }

    if (idx >= argc) {
        print_usage(stderr);
        return API_EXIT_USAGE;
    }

    const char *sub = argv[idx];
    int sub_argc = argc - (idx + 1);
    char **sub_argv = argv + (idx + 1);

    if (strcmp(sub, "status") == 0) return cmd_noarg(&g, "system.status", sub_argc, sub_argv);
    if (strcmp(sub, "caps") == 0) return cmd_noarg(&g, "system.caps", sub_argc, sub_argv);
    if (strcmp(sub, "device-info") == 0) return cmd_noarg(&g, "device.info", sub_argc, sub_argv);
    if (strcmp(sub, "battery") == 0) return cmd_noarg(&g, "device.battery", sub_argc, sub_argv);
    if (strcmp(sub, "brightness") == 0) return cmd_brightness(&g, sub_argc, sub_argv);
    if (strcmp(sub, "volume") == 0) return cmd_volume(&g, sub_argc, sub_argv);
    if (strcmp(sub, "vibrate") == 0) return cmd_vibrate(&g, sub_argc, sub_argv);
    if (strcmp(sub, "torch") == 0) return cmd_torch(&g, sub_argc, sub_argv);
    if (strcmp(sub, "tts") == 0) return cmd_tts(&g, sub_argc, sub_argv);
    if (strcmp(sub, "sensor") == 0) return cmd_sensor(&g, sub_argc, sub_argv);
    if (strcmp(sub, "toast") == 0) return cmd_toast(&g, sub_argc, sub_argv);
    if (strcmp(sub, "notify") == 0) return cmd_notify(&g, sub_argc, sub_argv);
    if (strcmp(sub, "dialog") == 0) return cmd_dialog(&g, sub_argc, sub_argv);
    if (strcmp(sub, "share") == 0) return cmd_share(&g, sub_argc, sub_argv);
    if (strcmp(sub, "clipboard-get") == 0) return cmd_clipboard_get(&g, sub_argc, sub_argv);
    if (strcmp(sub, "clipboard-set") == 0) return cmd_clipboard_set(&g, sub_argc, sub_argv);
    if (strcmp(sub, "biometric") == 0) return cmd_biometric(&g, sub_argc, sub_argv);
    if (strcmp(sub, "location") == 0) return cmd_location(&g, sub_argc, sub_argv);
    if (strcmp(sub, "network-info") == 0) return cmd_noarg(&g, "network.info", sub_argc, sub_argv);
    if (strcmp(sub, "wifi-info") == 0) return cmd_noarg(&g, "wifi.info", sub_argc, sub_argv);
    if (strcmp(sub, "wifi-scan") == 0) return cmd_noarg(&g, "wifi.scan", sub_argc, sub_argv);
    if (strcmp(sub, "camera-info") == 0) return cmd_noarg(&g, "camera.info", sub_argc, sub_argv);
    if (strcmp(sub, "camera-photo") == 0) return cmd_camera_photo(&g, sub_argc, sub_argv);
    if (strcmp(sub, "bt-status") == 0) return cmd_noarg(&g, "bt.status", sub_argc, sub_argv);
    if (strcmp(sub, "bt-scan") == 0) return cmd_bt_scan(&g, sub_argc, sub_argv);
    if (strcmp(sub, "nfc-status") == 0) return cmd_noarg(&g, "nfc.status", sub_argc, sub_argv);
    if (strcmp(sub, "ir-frequencies") == 0) return cmd_noarg(&g, "ir.frequencies", sub_argc, sub_argv);
    if (strcmp(sub, "ir-transmit") == 0) return cmd_ir_transmit(&g, sub_argc, sub_argv);
    if (strcmp(sub, "list-applets") == 0) return cmd_list_applets();

    fprintf(stderr, "oronix-api: unknown subcommand: %s\n", sub);
    print_usage(stderr);
    return API_EXIT_USAGE;
}
