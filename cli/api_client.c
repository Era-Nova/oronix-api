#define _POSIX_C_SOURCE 200809L

#include "api_client.h"

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

/* ======================== SIGNAL STATE ======================== */

static volatile sig_atomic_t g_stop_signal = 0;

static void api_sig_handler(int sig) {
    if (!g_stop_signal) {
        g_stop_signal = (sig_atomic_t)sig;
    }
}

int oronix_api_client_proto_version(void) {
    return (int)VAPI_PROTO_VER;
}

const char *api_resolve_sock(const char *override_sock) {
    if (override_sock && override_sock[0] != '\0') {
        return override_sock;
    }
    const char *env_sock = getenv("ORONIX_API_SOCK");
    if (env_sock && env_sock[0] != '\0') {
        return env_sock;
    }
    return VAPI_DEFAULT_GUEST_SOCK;
}

void api_call_opts_init(struct api_call_opts *opts, const char *prog_name) {
    memset(opts, 0, sizeof(*opts));
    opts->prog_name = (prog_name && prog_name[0] != '\0') ? prog_name : "oronix-api";
    opts->timeout_ms = VAPI_DEFAULT_TIMEOUT_MS;
    opts->send_fd = -1;
}

/* ======================== SAFE BOUNDED JSON BUILDER ======================== */

void api_jbuf_init(struct api_jbuf *jb, size_t max_cap) {
    memset(jb, 0, sizeof(*jb));
    if (max_cap == 0U || max_cap > VAPI_MAX_PAYLOAD_LEN + 1U) {
        max_cap = VAPI_MAX_PAYLOAD_LEN + 1U;
    }
    size_t init_cap = max_cap < 256U ? max_cap : 256U;
    jb->buf = (char *)malloc(init_cap);
    if (!jb->buf) {
        jb->overflow = true;
        return;
    }
    jb->buf[0] = '\0';
    jb->cap = init_cap;
    jb->max_cap = max_cap;
    jb->heap = true;
}

void api_jbuf_init_buf(struct api_jbuf *jb, char *storage, size_t cap) {
    memset(jb, 0, sizeof(*jb));
    if (!storage || cap == 0U) {
        jb->overflow = true;
        return;
    }
    jb->buf = storage;
    jb->buf[0] = '\0';
    jb->cap = cap;
    jb->max_cap = cap;
    jb->heap = false;
}

void api_jbuf_free(struct api_jbuf *jb) {
    if (jb->heap && jb->buf) {
        free(jb->buf);
    }
    jb->buf = NULL;
    jb->len = 0;
    jb->cap = 0;
    jb->heap = false;
}

bool api_jbuf_ok(const struct api_jbuf *jb) {
    return jb && !jb->overflow && jb->buf != NULL;
}

static bool jbuf_reserve(struct api_jbuf *jb, size_t extra) {
    if (!jb || jb->overflow || !jb->buf) return false;
    if (extra >= jb->max_cap || jb->len + extra >= jb->max_cap) {
        jb->overflow = true;
        return false;
    }
    size_t needed = jb->len + extra + 1U;
    if (needed <= jb->cap) return true;
    if (!jb->heap) {
        jb->overflow = true;
        return false;
    }
    size_t new_cap = jb->cap;
    while (new_cap < needed) {
        if (new_cap > jb->max_cap / 2U) {
            new_cap = jb->max_cap;
            break;
        }
        new_cap *= 2U;
    }
    if (new_cap < needed) {
        jb->overflow = true;
        return false;
    }
    char *nb = (char *)realloc(jb->buf, new_cap);
    if (!nb) {
        jb->overflow = true;
        return false;
    }
    jb->buf = nb;
    jb->cap = new_cap;
    return true;
}

static void jbuf_put_raw(struct api_jbuf *jb, const char *s, size_t n) {
    if (!jbuf_reserve(jb, n)) return;
    if (n > 0U) {
        memcpy(jb->buf + jb->len, s, n);
        jb->len += n;
    }
    jb->buf[jb->len] = '\0';
}

static void jbuf_put_ch(struct api_jbuf *jb, char c) {
    if (!jbuf_reserve(jb, 1U)) return;
    jb->buf[jb->len++] = c;
    jb->buf[jb->len] = '\0';
}

static void jbuf_before_val(struct api_jbuf *jb) {
    if (!api_jbuf_ok(jb)) return;
    if (!jb->expect_val && jb->depth > 0 && jb->need_comma[jb->depth - 1]) {
        jbuf_put_ch(jb, ',');
    }
    jb->expect_val = false;
}

static void jbuf_after_val(struct api_jbuf *jb) {
    if (jb->depth > 0) {
        jb->need_comma[jb->depth - 1] = true;
    }
}

static void jbuf_append_escaped(struct api_jbuf *jb, const char *s, size_t n) {
    jbuf_put_ch(jb, '"');
    for (size_t i = 0; i < n && api_jbuf_ok(jb); i++) {
        unsigned char c = (unsigned char)s[i];
        switch (c) {
            case '"':  jbuf_put_raw(jb, "\\\"", 2U); break;
            case '\\': jbuf_put_raw(jb, "\\\\", 2U); break;
            case '\b': jbuf_put_raw(jb, "\\b", 2U);  break;
            case '\f': jbuf_put_raw(jb, "\\f", 2U);  break;
            case '\n': jbuf_put_raw(jb, "\\n", 2U);  break;
            case '\r': jbuf_put_raw(jb, "\\r", 2U);  break;
            case '\t': jbuf_put_raw(jb, "\\t", 2U);  break;
            default:
                if (c < 0x20U) {
                    char esc[7];
                    int en = snprintf(esc, sizeof(esc), "\\u%04x", (unsigned int)c);
                    if (en == 6) {
                        jbuf_put_raw(jb, esc, 6U);
                    } else {
                        jb->overflow = true;
                    }
                } else {
                    jbuf_put_ch(jb, (char)c);
                }
                break;
        }
    }
    jbuf_put_ch(jb, '"');
}

void api_jbuf_obj_begin(struct api_jbuf *jb) {
    jbuf_before_val(jb);
    if (!api_jbuf_ok(jb)) return;
    if (jb->depth >= API_JBUF_MAX_DEPTH) {
        jb->overflow = true;
        return;
    }
    jb->need_comma[jb->depth++] = false;
    jbuf_put_ch(jb, '{');
}

void api_jbuf_obj_end(struct api_jbuf *jb) {
    if (!api_jbuf_ok(jb)) return;
    if (jb->depth <= 0) {
        jb->overflow = true;
        return;
    }
    jb->depth--;
    jb->expect_val = false;
    jbuf_put_ch(jb, '}');
    jbuf_after_val(jb);
}

void api_jbuf_arr_begin(struct api_jbuf *jb) {
    jbuf_before_val(jb);
    if (!api_jbuf_ok(jb)) return;
    if (jb->depth >= API_JBUF_MAX_DEPTH) {
        jb->overflow = true;
        return;
    }
    jb->need_comma[jb->depth++] = false;
    jbuf_put_ch(jb, '[');
}

void api_jbuf_arr_end(struct api_jbuf *jb) {
    if (!api_jbuf_ok(jb)) return;
    if (jb->depth <= 0) {
        jb->overflow = true;
        return;
    }
    jb->depth--;
    jb->expect_val = false;
    jbuf_put_ch(jb, ']');
    jbuf_after_val(jb);
}

void api_jbuf_key(struct api_jbuf *jb, const char *key) {
    if (!api_jbuf_ok(jb) || !key) return;
    if (jb->depth > 0 && jb->need_comma[jb->depth - 1]) {
        jbuf_put_ch(jb, ',');
    }
    jbuf_append_escaped(jb, key, strlen(key));
    jbuf_put_ch(jb, ':');
    jb->expect_val = true;
}

void api_jbuf_str_n(struct api_jbuf *jb, const char *s, size_t n) {
    jbuf_before_val(jb);
    if (!api_jbuf_ok(jb)) return;
    if (!s) {
        jbuf_put_raw(jb, "null", 4U);
    } else {
        jbuf_append_escaped(jb, s, n);
    }
    jbuf_after_val(jb);
}

void api_jbuf_str(struct api_jbuf *jb, const char *s) {
    if (!s) {
        api_jbuf_null(jb);
        return;
    }
    api_jbuf_str_n(jb, s, strlen(s));
}

void api_jbuf_int(struct api_jbuf *jb, int64_t val) {
    jbuf_before_val(jb);
    if (!api_jbuf_ok(jb)) return;
    char tmp[32];
    int n = snprintf(tmp, sizeof(tmp), "%" PRId64, val);
    if (n <= 0 || (size_t)n >= sizeof(tmp)) {
        jb->overflow = true;
        return;
    }
    jbuf_put_raw(jb, tmp, (size_t)n);
    jbuf_after_val(jb);
}

void api_jbuf_uint(struct api_jbuf *jb, uint64_t val) {
    jbuf_before_val(jb);
    if (!api_jbuf_ok(jb)) return;
    char tmp[32];
    int n = snprintf(tmp, sizeof(tmp), "%" PRIu64, val);
    if (n <= 0 || (size_t)n >= sizeof(tmp)) {
        jb->overflow = true;
        return;
    }
    jbuf_put_raw(jb, tmp, (size_t)n);
    jbuf_after_val(jb);
}

void api_jbuf_double(struct api_jbuf *jb, double val) {
    jbuf_before_val(jb);
    if (!api_jbuf_ok(jb)) return;
    if (!(val == val) || (val - val != 0.0)) {
        jbuf_put_raw(jb, "null", 4U);
        jbuf_after_val(jb);
        return;
    }
    char tmp[64];
    int n = snprintf(tmp, sizeof(tmp), "%.15g", val);
    if (n <= 0 || (size_t)n >= sizeof(tmp)) {
        jb->overflow = true;
        return;
    }
    jbuf_put_raw(jb, tmp, (size_t)n);
    jbuf_after_val(jb);
}

void api_jbuf_bool(struct api_jbuf *jb, bool val) {
    jbuf_before_val(jb);
    if (!api_jbuf_ok(jb)) return;
    if (val) {
        jbuf_put_raw(jb, "true", 4U);
    } else {
        jbuf_put_raw(jb, "false", 5U);
    }
    jbuf_after_val(jb);
}

void api_jbuf_null(struct api_jbuf *jb) {
    jbuf_before_val(jb);
    if (!api_jbuf_ok(jb)) return;
    jbuf_put_raw(jb, "null", 4U);
    jbuf_after_val(jb);
}

void api_jbuf_raw(struct api_jbuf *jb, const char *raw, size_t len) {
    jbuf_before_val(jb);
    if (!api_jbuf_ok(jb)) return;
    if (!raw || len == 0U) {
        jbuf_put_raw(jb, "null", 4U);
    } else {
        jbuf_put_raw(jb, raw, len);
    }
    jbuf_after_val(jb);
}

void api_jbuf_kv_str(struct api_jbuf *jb, const char *key, const char *val) {
    api_jbuf_key(jb, key);
    api_jbuf_str(jb, val);
}

void api_jbuf_kv_str_n(struct api_jbuf *jb, const char *key, const char *val, size_t n) {
    api_jbuf_key(jb, key);
    api_jbuf_str_n(jb, val, n);
}

void api_jbuf_kv_int(struct api_jbuf *jb, const char *key, int64_t val) {
    api_jbuf_key(jb, key);
    api_jbuf_int(jb, val);
}

void api_jbuf_kv_double(struct api_jbuf *jb, const char *key, double val) {
    api_jbuf_key(jb, key);
    api_jbuf_double(jb, val);
}

void api_jbuf_kv_bool(struct api_jbuf *jb, const char *key, bool val) {
    api_jbuf_key(jb, key);
    api_jbuf_bool(jb, val);
}

void api_jbuf_kv_raw(struct api_jbuf *jb, const char *key, const char *raw, size_t len) {
    api_jbuf_key(jb, key);
    api_jbuf_raw(jb, raw, len);
}

void api_jbuf_kv_obj_begin(struct api_jbuf *jb, const char *key) {
    api_jbuf_key(jb, key);
    api_jbuf_obj_begin(jb);
}

void api_jbuf_kv_arr_begin(struct api_jbuf *jb, const char *key) {
    api_jbuf_key(jb, key);
    api_jbuf_arr_begin(jb);
}

void api_jbuf_add_csv_strings(struct api_jbuf *jb, const char *key, const char *csv) {
    api_jbuf_kv_arr_begin(jb, key);
    if (csv && csv[0] != '\0') {
        const char *p = csv;
        while (*p != '\0') {
            const char *comma = strchr(p, ',');
            const char *end = comma ? comma : (p + strlen(p));
            while (p < end && (*p == ' ' || *p == '\t')) p++;
            const char *trim_end = end;
            while (trim_end > p && (trim_end[-1] == ' ' || trim_end[-1] == '\t')) trim_end--;
            if (trim_end > p) {
                api_jbuf_str_n(jb, p, (size_t)(trim_end - p));
            }
            if (!comma) break;
            p = comma + 1;
        }
    }
    api_jbuf_arr_end(jb);
}

bool api_jbuf_add_csv_ints(struct api_jbuf *jb, const char *key, const char *csv) {
    if (!csv || csv[0] == '\0') return false;
    api_jbuf_kv_arr_begin(jb, key);
    int count = 0;
    const char *p = csv;
    while (*p != '\0') {
        const char *comma = strchr(p, ',');
        const char *end = comma ? comma : (p + strlen(p));
        while (p < end && (*p == ' ' || *p == '\t')) p++;
        const char *trim_end = end;
        while (trim_end > p && (trim_end[-1] == ' ' || trim_end[-1] == '\t')) trim_end--;
        if (trim_end <= p) return false;
        char num_buf[32];
        size_t nlen = (size_t)(trim_end - p);
        if (nlen >= sizeof(num_buf)) return false;
        memcpy(num_buf, p, nlen);
        num_buf[nlen] = '\0';
        int64_t val = 0;
        if (!api_parse_int64(num_buf, &val) || val <= 0) return false;
        api_jbuf_int(jb, val);
        count++;
        if (!comma) break;
        p = comma + 1;
    }
    api_jbuf_arr_end(jb);
    return count > 0 && api_jbuf_ok(jb);
}

/* ======================== LIGHTWEIGHT JSON EXTRACTOR ======================== */

static size_t skip_ws(const char *s, size_t len, size_t pos) {
    while (pos < len) {
        char c = s[pos];
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            pos++;
        } else {
            break;
        }
    }
    return pos;
}

static int hex_val(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
    if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
    return -1;
}

static bool parse_hex4(const char *s, size_t len, size_t pos, uint32_t *out) {
    if (pos + 4U > len) return false;
    uint32_t v = 0;
    for (size_t i = 0; i < 4U; i++) {
        int h = hex_val(s[pos + i]);
        if (h < 0) return false;
        v = (v << 4) | (uint32_t)h;
    }
    *out = v;
    return true;
}

static bool scan_string(const char *s, size_t len, size_t *pos) {
    size_t i = *pos;
    if (i >= len || s[i] != '"') return false;
    i++;
    while (i < len) {
        unsigned char c = (unsigned char)s[i++];
        if (c == '"') {
            *pos = i;
            return true;
        }
        if (c < 0x20U) return false;
        if (c == '\\') {
            if (i >= len) return false;
            char esc = s[i++];
            switch (esc) {
                case '"': case '\\': case '/': case 'b':
                case 'f': case 'n':  case 'r': case 't':
                    break;
                case 'u': {
                    uint32_t cp = 0;
                    if (!parse_hex4(s, len, i, &cp)) return false;
                    i += 4U;
                    break;
                }
                default:
                    return false;
            }
        }
    }
    return false;
}

static bool scan_number(const char *s, size_t len, size_t *pos) {
    size_t i = *pos;
    if (i < len && s[i] == '-') i++;
    if (i >= len) return false;
    if (s[i] == '0') {
        i++;
    } else if (s[i] >= '1' && s[i] <= '9') {
        while (i < len && s[i] >= '0' && s[i] <= '9') i++;
    } else {
        return false;
    }
    if (i < len && s[i] == '.') {
        i++;
        if (i >= len || s[i] < '0' || s[i] > '9') return false;
        while (i < len && s[i] >= '0' && s[i] <= '9') i++;
    }
    if (i < len && (s[i] == 'e' || s[i] == 'E')) {
        i++;
        if (i < len && (s[i] == '+' || s[i] == '-')) i++;
        if (i >= len || s[i] < '0' || s[i] > '9') return false;
        while (i < len && s[i] >= '0' && s[i] <= '9') i++;
    }
    *pos = i;
    return true;
}

static bool scan_value(const char *s, size_t len, size_t *pos, int depth, enum api_json_type *type_out);

static bool scan_array(const char *s, size_t len, size_t *pos, int depth) {
    if (depth > API_JSON_MAX_DEPTH) return false;
    size_t i = *pos;
    if (i >= len || s[i] != '[') return false;
    i = skip_ws(s, len, i + 1U);
    if (i < len && s[i] == ']') {
        *pos = i + 1U;
        return true;
    }
    while (i < len) {
        enum api_json_type t = API_JSON_NULL;
        if (!scan_value(s, len, &i, depth + 1, &t)) return false;
        i = skip_ws(s, len, i);
        if (i >= len) return false;
        if (s[i] == ']') {
            *pos = i + 1U;
            return true;
        }
        if (s[i] != ',') return false;
        i = skip_ws(s, len, i + 1U);
    }
    return false;
}

static bool scan_object(const char *s, size_t len, size_t *pos, int depth) {
    if (depth > API_JSON_MAX_DEPTH) return false;
    size_t i = *pos;
    if (i >= len || s[i] != '{') return false;
    i = skip_ws(s, len, i + 1U);
    if (i < len && s[i] == '}') {
        *pos = i + 1U;
        return true;
    }
    while (i < len) {
        if (!scan_string(s, len, &i)) return false;
        i = skip_ws(s, len, i);
        if (i >= len || s[i] != ':') return false;
        i = skip_ws(s, len, i + 1U);
        enum api_json_type t = API_JSON_NULL;
        if (!scan_value(s, len, &i, depth + 1, &t)) return false;
        i = skip_ws(s, len, i);
        if (i >= len) return false;
        if (s[i] == '}') {
            *pos = i + 1U;
            return true;
        }
        if (s[i] != ',') return false;
        i = skip_ws(s, len, i + 1U);
    }
    return false;
}

static bool scan_value(const char *s, size_t len, size_t *pos, int depth, enum api_json_type *type_out) {
    if (depth > API_JSON_MAX_DEPTH) return false;
    size_t i = skip_ws(s, len, *pos);
    if (i >= len) return false;
    char c = s[i];
    if (c == '{') {
        if (!scan_object(s, len, &i, depth)) return false;
        if (type_out) *type_out = API_JSON_OBJECT;
    } else if (c == '[') {
        if (!scan_array(s, len, &i, depth)) return false;
        if (type_out) *type_out = API_JSON_ARRAY;
    } else if (c == '"') {
        if (!scan_string(s, len, &i)) return false;
        if (type_out) *type_out = API_JSON_STRING;
    } else if (c == 't' && i + 4U <= len && memcmp(s + i, "true", 4U) == 0) {
        i += 4U;
        if (type_out) *type_out = API_JSON_BOOL;
    } else if (c == 'f' && i + 5U <= len && memcmp(s + i, "false", 5U) == 0) {
        i += 5U;
        if (type_out) *type_out = API_JSON_BOOL;
    } else if (c == 'n' && i + 4U <= len && memcmp(s + i, "null", 4U) == 0) {
        i += 4U;
        if (type_out) *type_out = API_JSON_NULL;
    } else if (c == '-' || (c >= '0' && c <= '9')) {
        if (!scan_number(s, len, &i)) return false;
        if (type_out) *type_out = API_JSON_NUMBER;
    } else {
        return false;
    }
    *pos = i;
    return true;
}

static bool append_utf8(uint32_t cp, char *dst, size_t dst_cap, size_t *pos) {
    char tmp[4];
    size_t n = 0;
    if (cp <= 0x7FU) {
        tmp[0] = (char)cp;
        n = 1U;
    } else if (cp <= 0x7FFU) {
        tmp[0] = (char)(0xC0U | (cp >> 6));
        tmp[1] = (char)(0x80U | (cp & 0x3FU));
        n = 2U;
    } else if (cp <= 0xFFFFU) {
        tmp[0] = (char)(0xE0U | (cp >> 12));
        tmp[1] = (char)(0x80U | ((cp >> 6) & 0x3FU));
        tmp[2] = (char)(0x80U | (cp & 0x3FU));
        n = 3U;
    } else if (cp <= 0x10FFFFU) {
        tmp[0] = (char)(0xF0U | (cp >> 18));
        tmp[1] = (char)(0x80U | ((cp >> 12) & 0x3FU));
        tmp[2] = (char)(0x80U | ((cp >> 6) & 0x3FU));
        tmp[3] = (char)(0x80U | (cp & 0x3FU));
        n = 4U;
    } else {
        return false;
    }
    if (*pos + n >= dst_cap) return false;
    memcpy(dst + *pos, tmp, n);
    *pos += n;
    return true;
}

bool api_json_unescape_string(
        const char *raw_quoted,
        size_t raw_len,
        char *dst,
        size_t dst_cap,
        size_t *out_len) {
    if (!raw_quoted || raw_len < 2U || raw_quoted[0] != '"' || raw_quoted[raw_len - 1U] != '"') {
        return false;
    }
    if (!dst || dst_cap == 0U) return false;
    size_t out = 0;
    size_t i = 1U;
    size_t end = raw_len - 1U;
    while (i < end) {
        unsigned char c = (unsigned char)raw_quoted[i++];
        if (c < 0x20U) return false;
        if (c != '\\') {
            if (out + 1U >= dst_cap) return false;
            dst[out++] = (char)c;
            continue;
        }
        if (i >= end) return false;
        char esc = raw_quoted[i++];
        char plain = 0;
        switch (esc) {
            case '"':  plain = '"';  break;
            case '\\': plain = '\\'; break;
            case '/':  plain = '/';  break;
            case 'b':  plain = '\b'; break;
            case 'f':  plain = '\f'; break;
            case 'n':  plain = '\n'; break;
            case 'r':  plain = '\r'; break;
            case 't':  plain = '\t'; break;
            case 'u': {
                uint32_t cp = 0;
                if (!parse_hex4(raw_quoted, end, i, &cp)) return false;
                i += 4U;
                if (cp >= 0xD800U && cp <= 0xDBFFU) {
                    if (i + 6U <= end && raw_quoted[i] == '\\' && raw_quoted[i + 1U] == 'u') {
                        uint32_t low = 0;
                        if (parse_hex4(raw_quoted, end, i + 2U, &low) &&
                            low >= 0xDC00U && low <= 0xDFFFU) {
                            i += 6U;
                            cp = 0x10000U + (((cp - 0xD800U) << 10) | (low - 0xDC00U));
                        } else {
                            cp = 0xFFFDU;
                        }
                    } else {
                        cp = 0xFFFDU;
                    }
                } else if (cp >= 0xDC00U && cp <= 0xDFFFU) {
                    cp = 0xFFFDU;
                }
                if (!append_utf8(cp, dst, dst_cap, &out)) return false;
                continue;
            }
            default:
                return false;
        }
        if (out + 1U >= dst_cap) return false;
        dst[out++] = plain;
    }
    dst[out] = '\0';
    if (out_len) *out_len = out;
    return true;
}

static bool json_key_matches(const char *raw_quoted, size_t raw_len, const char *target) {
    size_t tlen = strlen(target);
    if (raw_len >= 2U && memchr(raw_quoted + 1U, '\\', raw_len - 2U) == NULL) {
        return (raw_len - 2U) == tlen && memcmp(raw_quoted + 1U, target, tlen) == 0;
    }
    char stack_buf[128];
    char *buf = stack_buf;
    size_t cap = sizeof(stack_buf);
    if (raw_len + 1U > cap) {
        buf = (char *)malloc(raw_len + 1U);
        if (!buf) return false;
        cap = raw_len + 1U;
    }
    size_t ulen = 0;
    bool ok = api_json_unescape_string(raw_quoted, raw_len, buf, cap, &ulen) &&
              ulen == tlen && memcmp(buf, target, tlen) == 0;
    if (buf != stack_buf) free(buf);
    return ok;
}

bool api_json_find_field(
        const char *json,
        size_t json_len,
        const char *key,
        struct api_json_val *out) {
    if (!json || !key || !out) return false;
    size_t i = skip_ws(json, json_len, 0U);
    if (i >= json_len || json[i] != '{') return false;
    i = skip_ws(json, json_len, i + 1U);
    if (i < json_len && json[i] == '}') return false;

    while (i < json_len) {
        size_t kstart = i;
        if (!scan_string(json, json_len, &i)) return false;
        size_t klen = i - kstart;
        bool match = json_key_matches(json + kstart, klen, key);

        i = skip_ws(json, json_len, i);
        if (i >= json_len || json[i] != ':') return false;
        i = skip_ws(json, json_len, i + 1U);

        size_t vstart = i;
        enum api_json_type vtype = API_JSON_NULL;
        if (!scan_value(json, json_len, &i, 0, &vtype)) return false;
        size_t vlen = i - vstart;

        if (match) {
            out->ptr = json + vstart;
            out->len = vlen;
            out->type = vtype;
            return true;
        }

        i = skip_ws(json, json_len, i);
        if (i >= json_len) return false;
        if (json[i] == '}') return false;
        if (json[i] != ',') return false;
        i = skip_ws(json, json_len, i + 1U);
    }
    return false;
}

bool api_json_get_bool(const char *json, size_t json_len, const char *key, bool *out) {
    struct api_json_val v;
    if (!out || !api_json_find_field(json, json_len, key, &v) || v.type != API_JSON_BOOL) {
        return false;
    }
    *out = (v.len == 4U && memcmp(v.ptr, "true", 4U) == 0);
    return true;
}

bool api_json_get_int64(const char *json, size_t json_len, const char *key, int64_t *out) {
    struct api_json_val v;
    if (!out || !api_json_find_field(json, json_len, key, &v) || v.type != API_JSON_NUMBER) {
        return false;
    }
    if (v.len == 0U || v.len >= 32U) return false;
    char tmp[32];
    memcpy(tmp, v.ptr, v.len);
    tmp[v.len] = '\0';
    return api_parse_int64(tmp, out);
}

bool api_json_get_string(
        const char *json,
        size_t json_len,
        const char *key,
        char *dst,
        size_t dst_cap,
        size_t *out_len) {
    struct api_json_val v;
    if (!api_json_find_field(json, json_len, key, &v) || v.type != API_JSON_STRING) {
        return false;
    }
    return api_json_unescape_string(v.ptr, v.len, dst, dst_cap, out_len);
}

char *api_json_dup_string(const char *json, size_t json_len, const char *key, size_t *out_len) {
    struct api_json_val v;
    if (!api_json_find_field(json, json_len, key, &v) || v.type != API_JSON_STRING) {
        return NULL;
    }
    char *buf = (char *)malloc(v.len + 1U);
    if (!buf) return NULL;
    if (!api_json_unescape_string(v.ptr, v.len, buf, v.len + 1U, out_len)) {
        free(buf);
        return NULL;
    }
    return buf;
}

/* ======================== SEQPACKET + SCM_RIGHTS CLIENT ======================== */

static uint64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0ULL;
    }
    return ((uint64_t)ts.tv_sec * 1000ULL) + (uint64_t)(ts.tv_nsec / 1000000L);
}

static int send_packet(
        int sfd,
        const struct vapi_msg_hdr *hdr,
        const char *payload,
        size_t payload_len,
        int send_fd,
        int extra_flags) {
    struct iovec iov[2];
    iov[0].iov_base = (void *)hdr;
    iov[0].iov_len = sizeof(*hdr);
    iov[1].iov_base = (void *)payload;
    iov[1].iov_len = payload_len;

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = iov;
    msg.msg_iovlen = (payload && payload_len > 0U) ? 2 : 1;

    union {
        char buf[CMSG_SPACE(sizeof(int))];
        struct cmsghdr align;
    } cmsg_u;
    memset(&cmsg_u, 0, sizeof(cmsg_u));

    if (send_fd >= 0) {
        msg.msg_control = cmsg_u.buf;
        msg.msg_controllen = CMSG_SPACE(sizeof(int));
        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cmsg), &send_fd, sizeof(int));
    }

    size_t expected = sizeof(*hdr) + payload_len;
    ssize_t sent;
    do {
        sent = sendmsg(sfd, &msg, MSG_NOSIGNAL | extra_flags);
    } while (sent < 0 && errno == EINTR && !g_stop_signal);

    return (sent == (ssize_t)expected) ? 0 : -1;
}

static void send_cancel_best_effort(int sfd, uint32_t req_id) {
    struct vapi_msg_hdr hdr;
    memset(&hdr, 0, sizeof(hdr));
    hdr.magic = VAPI_MAGIC;
    hdr.version = VAPI_PROTO_VER;
    hdr.msg_type = VAPI_MSG_CANCEL;
    hdr.flags = 0U;
    hdr.req_id = req_id;
    hdr.err = 0;
    hdr.payload_len = 0U;
    (void)send_packet(sfd, &hdr, NULL, 0U, -1, MSG_DONTWAIT);
}

static void print_api_error(
        const char *prog,
        const char *method,
        int32_t hdr_err,
        const char *payload,
        size_t payload_len) {
    char err_name[64] = {0};
    char err_msg[256] = {0};
    bool has_name = false;
    bool has_msg = false;

    if (payload && payload_len > 0U) {
        has_name = api_json_get_string(payload, payload_len, "error", err_name, sizeof(err_name), NULL);
        has_msg = api_json_get_string(payload, payload_len, "message", err_msg, sizeof(err_msg), NULL);
    }

    if (has_name && has_msg && err_msg[0] != '\0') {
        fprintf(stderr, "%s: %s: %s\n", prog, err_name, err_msg);
    } else if (has_msg && err_msg[0] != '\0') {
        fprintf(stderr, "%s: %s\n", prog, err_msg);
    } else if (has_name && err_name[0] != '\0') {
        fprintf(stderr, "%s: %s (%s)\n", prog, err_name, method);
    } else if (hdr_err < 0) {
        fprintf(stderr, "%s: %s failed: %s\n", prog, method, strerror((int)(-hdr_err)));
    } else {
        fprintf(stderr, "%s: %s failed\n", prog, method);
    }
}

int api_call(
        const struct api_call_opts *opts,
        const char *method,
        const char *params_json,
        struct api_response *resp) {
    static uint32_t s_req_seq = 0U;

    memset(resp, 0, sizeof(*resp));
    resp->recv_fd = -1;
    resp->exit_code = API_EXIT_ERR;

    const char *prog = (opts && opts->prog_name && opts->prog_name[0]) ? opts->prog_name : "oronix-api";
    if (!method || method[0] == '\0') {
        fprintf(stderr, "%s: missing API method name\n", prog);
        return API_EXIT_USAGE;
    }

    const char *sock_path = api_resolve_sock(opts ? opts->sock_path : NULL);
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t path_len = strlen(sock_path);
    if (path_len == 0U || path_len >= sizeof(addr.sun_path)) {
        fprintf(stderr, "%s: invalid socket path: %s\n", prog, sock_path);
        return API_EXIT_ERR;
    }
    memcpy(addr.sun_path, sock_path, path_len + 1U);

    struct api_jbuf jb;
    api_jbuf_init(&jb, VAPI_MAX_PAYLOAD_LEN + 1U);
    api_jbuf_obj_begin(&jb);
    api_jbuf_kv_str(&jb, "method", method);
    if (params_json && params_json[0] != '\0') {
        api_jbuf_kv_raw(&jb, "params", params_json, strlen(params_json));
    } else {
        api_jbuf_kv_raw(&jb, "params", "{}", 2U);
    }
    api_jbuf_obj_end(&jb);
    if (!api_jbuf_ok(&jb) || jb.len > VAPI_MAX_PAYLOAD_LEN) {
        fprintf(stderr, "%s: request JSON exceeds max payload size (%u bytes)\n",
            prog, VAPI_MAX_PAYLOAD_LEN);
        api_jbuf_free(&jb);
        return API_EXIT_ERR;
    }

    g_stop_signal = 0;
    struct sigaction sa_new, sa_old_int, sa_old_term;
    memset(&sa_new, 0, sizeof(sa_new));
    sa_new.sa_handler = api_sig_handler;
    sigemptyset(&sa_new.sa_mask);
    sa_new.sa_flags = 0;
    bool int_installed = (sigaction(SIGINT, &sa_new, &sa_old_int) == 0);
    bool term_installed = (sigaction(SIGTERM, &sa_new, &sa_old_term) == 0);

    int sfd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (sfd < 0) {
        fprintf(stderr, "%s: socket() failed: %s\n", prog, strerror(errno));
        goto out_restore_sig;
    }

    struct timeval snd_tv;
    snd_tv.tv_sec = 5;
    snd_tv.tv_usec = 0;
    (void)setsockopt(sfd, SOL_SOCKET, SO_SNDTIMEO, &snd_tv, sizeof(snd_tv));

    int crc;
    do {
        crc = connect(sfd, (struct sockaddr *)&addr, sizeof(addr));
    } while (crc < 0 && errno == EINTR && !g_stop_signal);
    if (g_stop_signal) {
        resp->cancelled = true;
        resp->signal_num = (int)g_stop_signal;
        resp->exit_code = 128 + resp->signal_num;
        goto out_close;
    }
    if (crc < 0) {
        fprintf(stderr, "%s: cannot connect to %s: %s\n", prog, sock_path, strerror(errno));
        resp->err = -errno;
        goto out_close;
    }

    uint32_t req_id = ++s_req_seq;
    if (req_id == 0U) req_id = ++s_req_seq;
    resp->req_id = req_id;

    int send_fd = (opts && opts->send_fd >= 0) ? opts->send_fd : -1;
    bool is_stream = opts ? opts->stream : false;
    bool want_fd = opts ? opts->want_fd : false;
    uint32_t timeout_ms = opts ? opts->timeout_ms : VAPI_DEFAULT_TIMEOUT_MS;
    bool timeout_explicit = opts ? opts->timeout_explicit : false;

    struct vapi_msg_hdr req_hdr;
    memset(&req_hdr, 0, sizeof(req_hdr));
    req_hdr.magic = VAPI_MAGIC;
    req_hdr.version = VAPI_PROTO_VER;
    req_hdr.msg_type = VAPI_MSG_REQ;
    req_hdr.flags = 0U;
    if (send_fd >= 0) req_hdr.flags |= VAPI_FLAG_HAS_FD;
    if (is_stream) req_hdr.flags |= VAPI_FLAG_STREAM;
    req_hdr.req_id = req_id;
    req_hdr.err = 0;
    req_hdr.payload_len = (uint32_t)jb.len;

    if (send_packet(sfd, &req_hdr, jb.buf, jb.len, send_fd, 0) != 0) {
        if (g_stop_signal) {
            resp->cancelled = true;
            resp->signal_num = (int)g_stop_signal;
            resp->exit_code = 128 + resp->signal_num;
        } else {
            fprintf(stderr, "%s: sendmsg() failed: %s\n", prog, strerror(errno));
            resp->err = -errno;
        }
        goto out_close;
    }

    size_t rx_cap = sizeof(struct vapi_msg_hdr) + VAPI_MAX_PAYLOAD_LEN + 1U;
    uint8_t *rx_buf = (uint8_t *)malloc(rx_cap);
    if (!rx_buf) {
        fprintf(stderr, "%s: out of memory\n", prog);
        resp->err = -ENOMEM;
        goto out_close;
    }

    bool has_deadline = (timeout_ms > 0U);
    uint64_t deadline_ms = has_deadline ? (monotonic_ms() + (uint64_t)timeout_ms) : 0ULL;

    for (;;) {
        if (g_stop_signal) {
            send_cancel_best_effort(sfd, req_id);
            resp->cancelled = true;
            resp->signal_num = (int)g_stop_signal;
            resp->exit_code = 128 + resp->signal_num;
            break;
        }

        int poll_ms = -1;
        if (has_deadline) {
            uint64_t now = monotonic_ms();
            if (now >= deadline_ms) {
                send_cancel_best_effort(sfd, req_id);
                fprintf(stderr, "%s: timed out waiting for %s\n", prog, method);
                resp->err = -ETIMEDOUT;
                resp->exit_code = API_EXIT_ERR;
                break;
            }
            uint64_t rem = deadline_ms - now;
            poll_ms = (rem > (uint64_t)INT_MAX) ? INT_MAX : (int)rem;
        }

        struct pollfd pfd;
        pfd.fd = sfd;
        pfd.events = POLLIN;
        pfd.revents = 0;

        int prc = poll(&pfd, 1, poll_ms);
        if (prc < 0) {
            if (errno == EINTR) continue;
            fprintf(stderr, "%s: poll() failed: %s\n", prog, strerror(errno));
            resp->err = -errno;
            break;
        }
        if (prc == 0) {
            send_cancel_best_effort(sfd, req_id);
            fprintf(stderr, "%s: timed out waiting for %s\n", prog, method);
            resp->err = -ETIMEDOUT;
            resp->exit_code = API_EXIT_ERR;
            break;
        }

        union {
            char buf[CMSG_SPACE(sizeof(int) * 4)];
            struct cmsghdr align;
        } cmsg_u;
        memset(&cmsg_u, 0, sizeof(cmsg_u));

        struct iovec iov;
        iov.iov_base = rx_buf;
        iov.iov_len = sizeof(struct vapi_msg_hdr) + VAPI_MAX_PAYLOAD_LEN;

        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cmsg_u.buf;
        msg.msg_controllen = sizeof(cmsg_u.buf);

        ssize_t n = recvmsg(sfd, &msg, MSG_CMSG_CLOEXEC);
        if (n < 0) {
            if (errno == EINTR) continue;
            fprintf(stderr, "%s: recvmsg() failed: %s\n", prog, strerror(errno));
            resp->err = -errno;
            break;
        }

        int recv_fd = -1;
        for (struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
             cmsg != NULL;
             cmsg = CMSG_NXTHDR(&msg, cmsg)) {
            if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
                size_t dlen = cmsg->cmsg_len > CMSG_LEN(0)
                    ? (size_t)(cmsg->cmsg_len - CMSG_LEN(0)) : 0U;
                size_t fd_count = dlen / sizeof(int);
                for (size_t i = 0; i < fd_count; i++) {
                    int tmp_fd = -1;
                    memcpy(&tmp_fd, CMSG_DATA(cmsg) + (i * sizeof(int)), sizeof(int));
                    if (tmp_fd >= 0) {
                        if (recv_fd < 0) {
                            recv_fd = tmp_fd;
                        } else {
                            close(tmp_fd);
                        }
                    }
                }
            }
        }

        if (n == 0) {
            if (recv_fd >= 0) close(recv_fd);
            fprintf(stderr, "%s: connection closed before response (%s)\n", prog, method);
            resp->err = -ECONNRESET;
            break;
        }

        if ((msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) != 0 ||
            (size_t)n < sizeof(struct vapi_msg_hdr)) {
            if (recv_fd >= 0) close(recv_fd);
            fprintf(stderr, "%s: truncated or malformed response packet\n", prog);
            resp->err = -EPROTO;
            break;
        }

        struct vapi_msg_hdr hdr;
        memcpy(&hdr, rx_buf, sizeof(hdr));
        if (hdr.magic != VAPI_MAGIC || hdr.version != VAPI_PROTO_VER) {
            if (recv_fd >= 0) close(recv_fd);
            fprintf(stderr, "%s: protocol mismatch (magic=0x%08x ver=%u)\n",
                prog, hdr.magic, hdr.version);
            resp->err = -EPROTO;
            break;
        }
        if (hdr.payload_len > VAPI_MAX_PAYLOAD_LEN ||
            (size_t)n != sizeof(struct vapi_msg_hdr) + (size_t)hdr.payload_len) {
            if (recv_fd >= 0) close(recv_fd);
            fprintf(stderr, "%s: invalid payload length (%u vs %zd bytes)\n",
                prog, hdr.payload_len, n);
            resp->err = -EPROTO;
            break;
        }
        if (hdr.req_id != req_id) {
            if (recv_fd >= 0) close(recv_fd);
            fprintf(stderr, "%s: mismatched response req_id (%u != %u)\n",
                prog, hdr.req_id, req_id);
            resp->err = -EPROTO;
            break;
        }

        char *pkt_payload = (char *)(rx_buf + sizeof(struct vapi_msg_hdr));
        pkt_payload[hdr.payload_len] = '\0';

        if (hdr.msg_type == VAPI_MSG_EVENT) {
            if (recv_fd >= 0) close(recv_fd);

            struct api_event ev;
            memset(&ev, 0, sizeof(ev));
            ev.req_id = hdr.req_id;
            ev.flags = hdr.flags;
            ev.event_type = (int32_t)VAPI_EVENT_DATA;
            ev.payload = pkt_payload;
            ev.payload_len = hdr.payload_len;

            int64_t et = 0;
            if (api_json_get_int64(pkt_payload, hdr.payload_len, "event_type", &et)) {
                ev.event_type = (int32_t)et;
            }
            ev.has_data = api_json_find_field(pkt_payload, hdr.payload_len, "data", &ev.data);

            if (((hdr.flags & VAPI_FLAG_ACTION_WAIT) != 0U ||
                 ev.event_type == (int32_t)VAPI_EVENT_ACTION_REQUIRED) &&
                !timeout_explicit) {
                uint64_t ext = monotonic_ms() + (uint64_t)VAPI_ACTION_TIMEOUT_MS;
                if (!has_deadline || ext > deadline_ms) {
                    has_deadline = true;
                    deadline_ms = ext;
                }
            } else if (is_stream && has_deadline && timeout_ms > 0U) {
                deadline_ms = monotonic_ms() + (uint64_t)timeout_ms;
            }

            if (opts && opts->on_event) {
                int cb_rc = opts->on_event(&ev, opts->on_event_ctx);
                if (cb_rc != 0) {
                    send_cancel_best_effort(sfd, req_id);
                    resp->ok = true;
                    resp->stopped_by_cb = true;
                    resp->exit_code = API_EXIT_OK;
                    break;
                }
            }
            continue;
        }

        if (hdr.msg_type == VAPI_MSG_RESP) {
            char *copy = (char *)malloc((size_t)hdr.payload_len + 1U);
            if (!copy) {
                if (recv_fd >= 0) close(recv_fd);
                fprintf(stderr, "%s: out of memory\n", prog);
                resp->err = -ENOMEM;
                break;
            }
            if (hdr.payload_len > 0U) {
                memcpy(copy, pkt_payload, hdr.payload_len);
            }
            copy[hdr.payload_len] = '\0';

            if (want_fd && (hdr.flags & VAPI_FLAG_HAS_FD) != 0U && recv_fd >= 0) {
                resp->recv_fd = recv_fd;
                recv_fd = -1;
            } else if (recv_fd >= 0) {
                close(recv_fd);
                recv_fd = -1;
            }

            resp->flags = hdr.flags;
            resp->err = hdr.err;
            resp->payload = copy;
            resp->payload_len = hdr.payload_len;

            bool json_ok = true;
            bool has_ok = api_json_get_bool(copy, hdr.payload_len, "ok", &json_ok);
            if (hdr.err < 0 || (has_ok && !json_ok)) {
                resp->ok = false;
                resp->exit_code = API_EXIT_ERR;
                print_api_error(prog, method, hdr.err, copy, hdr.payload_len);
            } else {
                resp->ok = true;
                resp->exit_code = API_EXIT_OK;
            }
            break;
        }

        if (recv_fd >= 0) close(recv_fd);
        fprintf(stderr, "%s: unexpected packet msg_type=%u\n", prog, hdr.msg_type);
        resp->err = -EPROTO;
        break;
    }

    free(rx_buf);

out_close:
    close(sfd);
out_restore_sig:
    if (int_installed) (void)sigaction(SIGINT, &sa_old_int, NULL);
    if (term_installed) (void)sigaction(SIGTERM, &sa_old_term, NULL);
    api_jbuf_free(&jb);
    return resp->exit_code;
}

void api_response_free(struct api_response *resp) {
    if (!resp) return;
    if (resp->recv_fd >= 0) {
        close(resp->recv_fd);
        resp->recv_fd = -1;
    }
    free(resp->payload);
    resp->payload = NULL;
    resp->payload_len = 0U;
}

/* ======================== SHARED CLI & IO HELPERS ======================== */

int api_write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t done = 0U;
    while (done < len) {
        ssize_t w = write(fd, p + done, len - done);
        if (w < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (w == 0) {
            errno = EIO;
            return -1;
        }
        done += (size_t)w;
    }
    return 0;
}

static int copy_fd_to_fd(int src_fd, int dst_fd) {
    uint8_t buf[16384];
    for (;;) {
        ssize_t n = read(src_fd, buf, sizeof(buf));
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return 0;
        if (api_write_all(dst_fd, buf, (size_t)n) != 0) {
            return -1;
        }
    }
}

int api_copy_fd_to_path(int src_fd, const char *dst_path, const char *prog_name) {
    const char *prog = prog_name ? prog_name : "oronix-api";
    if (!dst_path || strcmp(dst_path, "-") == 0) {
        if (copy_fd_to_fd(src_fd, STDOUT_FILENO) != 0) {
            fprintf(stderr, "%s: failed writing output to stdout: %s\n", prog, strerror(errno));
            return -1;
        }
        return 0;
    }

    struct stat st;
    bool use_atomic = true;
    if (stat(dst_path, &st) == 0 && !S_ISREG(st.st_mode)) {
        use_atomic = false;
    }

    if (use_atomic) {
        const char *slash = strrchr(dst_path, '/');
        size_t dir_len = slash ? (size_t)(slash - dst_path + 1) : 0U;
        const char *tmpl_suffix = ".oronix-api-tmp-XXXXXX";
        size_t slen = strlen(tmpl_suffix);
        char *tmp_path = (char *)malloc(dir_len + slen + 1U);
        if (tmp_path) {
            if (dir_len > 0U) {
                memcpy(tmp_path, dst_path, dir_len);
            }
            memcpy(tmp_path + dir_len, tmpl_suffix, slen + 1U);
            int tmp_fd = mkstemp(tmp_path);
            if (tmp_fd >= 0) {
                int fl = fcntl(tmp_fd, F_GETFD);
                if (fl >= 0) (void)fcntl(tmp_fd, F_SETFD, fl | FD_CLOEXEC);
                int copy_rc = copy_fd_to_fd(src_fd, tmp_fd);
                int copy_errno = errno;
                if (copy_rc == 0) {
                    (void)fchmod(tmp_fd, 0644);
                }
                int close_rc = close(tmp_fd);
                if (copy_rc != 0 || close_rc != 0) {
                    int err = (copy_rc != 0) ? copy_errno : errno;
                    (void)unlink(tmp_path);
                    free(tmp_path);
                    fprintf(stderr, "%s: failed writing %s: %s\n", prog, dst_path, strerror(err));
                    return -1;
                }
                if (rename(tmp_path, dst_path) != 0) {
                    int err = errno;
                    (void)unlink(tmp_path);
                    free(tmp_path);
                    fprintf(stderr, "%s: failed renaming temp file to %s: %s\n",
                        prog, dst_path, strerror(err));
                    return -1;
                }
                free(tmp_path);
                return 0;
            }
            free(tmp_path);
        }
    }

    int out_fd = open(dst_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (out_fd < 0) {
        fprintf(stderr, "%s: cannot open %s for writing: %s\n", prog, dst_path, strerror(errno));
        return -1;
    }
    int copy_rc = copy_fd_to_fd(src_fd, out_fd);
    int copy_errno = errno;
    int close_rc = close(out_fd);
    if (copy_rc != 0 || close_rc != 0) {
        fprintf(stderr, "%s: failed writing %s: %s\n",
            prog, dst_path, strerror(copy_rc != 0 ? copy_errno : errno));
        return -1;
    }
    return 0;
}

char *api_read_stdin_all(size_t max_bytes, bool strip_trailing_eol, size_t *out_len) {
    if (max_bytes == 0U || max_bytes > VAPI_MAX_PAYLOAD_LEN) {
        max_bytes = VAPI_MAX_PAYLOAD_LEN;
    }
    size_t cap = 256U;
    if (cap > max_bytes + 1U) cap = max_bytes + 1U;
    char *buf = (char *)malloc(cap);
    if (!buf) return NULL;
    size_t len = 0U;

    for (;;) {
        if (len >= max_bytes) break;
        if (len + 1U >= cap) {
            size_t ncap = cap * 2U;
            if (ncap > max_bytes + 1U) ncap = max_bytes + 1U;
            char *nb = (char *)realloc(buf, ncap);
            if (!nb) {
                free(buf);
                return NULL;
            }
            buf = nb;
            cap = ncap;
        }
        size_t to_read = (cap - 1U) - len;
        if (to_read > max_bytes - len) to_read = max_bytes - len;
        ssize_t n = read(STDIN_FILENO, buf + len, to_read);
        if (n < 0) {
            if (errno == EINTR) continue;
            free(buf);
            return NULL;
        }
        if (n == 0) break;
        len += (size_t)n;
    }

    if (strip_trailing_eol) {
        while (len > 0U && (buf[len - 1U] == '\n' || buf[len - 1U] == '\r')) {
            len--;
        }
    }
    buf[len] = '\0';
    if (out_len) *out_len = len;
    return buf;
}

char *api_join_args(int argc, char **argv, int start_idx, size_t *out_len) {
    size_t total = 0U;
    for (int i = start_idx; i < argc; i++) {
        if (i > start_idx) total++;
        total += strlen(argv[i]);
    }
    char *out = (char *)malloc(total + 1U);
    if (!out) return NULL;
    size_t pos = 0U;
    for (int i = start_idx; i < argc; i++) {
        if (i > start_idx) out[pos++] = ' ';
        size_t alen = strlen(argv[i]);
        memcpy(out + pos, argv[i], alen);
        pos += alen;
    }
    out[pos] = '\0';
    if (out_len) *out_len = pos;
    return out;
}

bool api_parse_int64(const char *s, int64_t *out) {
    if (!s || s[0] == '\0' || !out) return false;
    if (isspace((unsigned char)s[0])) return false;
    errno = 0;
    char *end = NULL;
    long long v = strtoll(s, &end, 10);
    if (errno != 0 || !end || end == s || *end != '\0') return false;
    *out = (int64_t)v;
    return true;
}

bool api_parse_double(const char *s, double *out) {
    if (!s || s[0] == '\0' || !out) return false;
    if (isspace((unsigned char)s[0])) return false;
    errno = 0;
    char *end = NULL;
    double v = strtod(s, &end);
    if (errno != 0 || !end || end == s || *end != '\0') return false;
    if (!(v == v) || (v - v != 0.0)) return false;
    *out = v;
    return true;
}

const char *api_basename(const char *path) {
    if (!path) return "";
    const char *slash = strrchr(path, '/');
    return slash ? (slash + 1) : path;
}

static bool ends_with_ci(const char *s, const char *suffix) {
    size_t slen = strlen(s);
    size_t suflen = strlen(suffix);
    if (slen < suflen) return false;
    const char *p = s + (slen - suflen);
    for (size_t i = 0; i < suflen; i++) {
        if (tolower((unsigned char)p[i]) != tolower((unsigned char)suffix[i])) {
            return false;
        }
    }
    return true;
}

const char *api_guess_mime(const char *path) {
    if (!path || path[0] == '\0') return "application/octet-stream";
    if (ends_with_ci(path, ".txt") || ends_with_ci(path, ".log") || ends_with_ci(path, ".md")) {
        return "text/plain";
    }
    if (ends_with_ci(path, ".json")) return "application/json";
    if (ends_with_ci(path, ".html") || ends_with_ci(path, ".htm")) return "text/html";
    if (ends_with_ci(path, ".jpg") || ends_with_ci(path, ".jpeg")) return "image/jpeg";
    if (ends_with_ci(path, ".png")) return "image/png";
    if (ends_with_ci(path, ".gif")) return "image/gif";
    if (ends_with_ci(path, ".webp")) return "image/webp";
    if (ends_with_ci(path, ".pdf")) return "application/pdf";
    if (ends_with_ci(path, ".mp3")) return "audio/mpeg";
    if (ends_with_ci(path, ".wav")) return "audio/wav";
    if (ends_with_ci(path, ".mp4")) return "video/mp4";
    if (ends_with_ci(path, ".zip")) return "application/zip";
    return "application/octet-stream";
}

int api_print_response_data(const struct api_response *resp, bool raw, bool quiet_empty) {
    if (!resp || !resp->payload || resp->payload_len == 0U) return 0;

    const char *ptr = resp->payload;
    size_t len = resp->payload_len;

    if (!raw) {
        struct api_json_val data_val;
        if (api_json_find_field(resp->payload, resp->payload_len, "data", &data_val)) {
            ptr = data_val.ptr;
            len = data_val.len;
            if (quiet_empty &&
                ((len == 2U && memcmp(ptr, "{}", 2U) == 0) ||
                 (len == 4U && memcmp(ptr, "null", 4U) == 0))) {
                return 0;
            }
        } else if (quiet_empty) {
            return 0;
        }
    }

    if (len == 0U) return 0;
    if (fwrite(ptr, 1U, len, stdout) != len) return -1;
    if (ptr[len - 1U] != '\n') {
        if (fputc('\n', stdout) == EOF) return -1;
    }
    return 0;
}

int api_print_clipboard_text(const struct api_response *resp) {
    if (!resp || !resp->payload || resp->payload_len == 0U) return 0;

    struct api_json_val data_val;
    char *text = NULL;
    size_t tlen = 0U;

    if (api_json_find_field(resp->payload, resp->payload_len, "data", &data_val)) {
        if (data_val.type == API_JSON_OBJECT) {
            text = api_json_dup_string(data_val.ptr, data_val.len, "text", &tlen);
        } else if (data_val.type == API_JSON_STRING) {
            text = (char *)malloc(data_val.len + 1U);
            if (text && !api_json_unescape_string(data_val.ptr, data_val.len, text, data_val.len + 1U, &tlen)) {
                free(text);
                text = NULL;
            }
        }
    } else {
        text = api_json_dup_string(resp->payload, resp->payload_len, "text", &tlen);
    }

    if (!text) return 0;
    int rc = 0;
    if (tlen > 0U && fwrite(text, 1U, tlen, stdout) != tlen) {
        rc = -1;
    }
    free(text);
    return rc;
}
