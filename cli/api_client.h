#ifndef ORONIX_API_CLIENT_H
#define ORONIX_API_CLIENT_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "jx_vapi_proto.h"

#define ORONIX_API_TOOLS_VERSION "1.0.0"

#define API_EXIT_OK      0
#define API_EXIT_ERR     1
#define API_EXIT_USAGE   2
#define API_EXIT_SIGINT  130
#define API_EXIT_SIGTERM 143

#define API_JBUF_MAX_DEPTH 16
#define API_JSON_MAX_DEPTH 32

/* ======================== SAFE BOUNDED JSON BUILDER ======================== */

struct api_jbuf {
    char *buf;
    size_t len;
    size_t cap;
    size_t max_cap;
    bool overflow;
    bool heap;
    bool expect_val;
    bool need_comma[API_JBUF_MAX_DEPTH];
    int depth;
};

void api_jbuf_init(struct api_jbuf *jb, size_t max_cap);
void api_jbuf_init_buf(struct api_jbuf *jb, char *storage, size_t cap);
void api_jbuf_free(struct api_jbuf *jb);
bool api_jbuf_ok(const struct api_jbuf *jb);

void api_jbuf_obj_begin(struct api_jbuf *jb);
void api_jbuf_obj_end(struct api_jbuf *jb);
void api_jbuf_arr_begin(struct api_jbuf *jb);
void api_jbuf_arr_end(struct api_jbuf *jb);
void api_jbuf_key(struct api_jbuf *jb, const char *key);
void api_jbuf_str_n(struct api_jbuf *jb, const char *s, size_t n);
void api_jbuf_str(struct api_jbuf *jb, const char *s);
void api_jbuf_int(struct api_jbuf *jb, int64_t val);
void api_jbuf_uint(struct api_jbuf *jb, uint64_t val);
void api_jbuf_double(struct api_jbuf *jb, double val);
void api_jbuf_bool(struct api_jbuf *jb, bool val);
void api_jbuf_null(struct api_jbuf *jb);
void api_jbuf_raw(struct api_jbuf *jb, const char *raw, size_t len);

void api_jbuf_kv_str(struct api_jbuf *jb, const char *key, const char *val);
void api_jbuf_kv_str_n(struct api_jbuf *jb, const char *key, const char *val, size_t n);
void api_jbuf_kv_int(struct api_jbuf *jb, const char *key, int64_t val);
void api_jbuf_kv_double(struct api_jbuf *jb, const char *key, double val);
void api_jbuf_kv_bool(struct api_jbuf *jb, const char *key, bool val);
void api_jbuf_kv_raw(struct api_jbuf *jb, const char *key, const char *raw, size_t len);
void api_jbuf_kv_obj_begin(struct api_jbuf *jb, const char *key);
void api_jbuf_kv_arr_begin(struct api_jbuf *jb, const char *key);

void api_jbuf_add_csv_strings(struct api_jbuf *jb, const char *key, const char *csv);
bool api_jbuf_add_csv_ints(struct api_jbuf *jb, const char *key, const char *csv);

/* ======================== LIGHTWEIGHT JSON EXTRACTOR ======================== */

enum api_json_type {
    API_JSON_NULL = 0,
    API_JSON_BOOL,
    API_JSON_NUMBER,
    API_JSON_STRING,
    API_JSON_ARRAY,
    API_JSON_OBJECT
};

struct api_json_val {
    const char *ptr;
    size_t len;
    enum api_json_type type;
};

bool api_json_find_field(const char *json, size_t json_len, const char *key, struct api_json_val *out);
bool api_json_get_bool(const char *json, size_t json_len, const char *key, bool *out);
bool api_json_get_int64(const char *json, size_t json_len, const char *key, int64_t *out);
bool api_json_unescape_string(const char *raw_quoted, size_t raw_len, char *dst, size_t dst_cap, size_t *out_len);
bool api_json_get_string(const char *json, size_t json_len, const char *key, char *dst, size_t dst_cap, size_t *out_len);
char *api_json_dup_string(const char *json, size_t json_len, const char *key, size_t *out_len);

/* ======================== SEQPACKET + SCM_RIGHTS CLIENT ======================== */

struct api_event {
    uint32_t req_id;
    uint32_t flags;
    int32_t event_type;
    const char *payload;
    size_t payload_len;
    struct api_json_val data;
    bool has_data;
};

/* Return 0 to keep receiving; return non-zero to stop early and send VAPI_MSG_CANCEL. */
typedef int (*api_event_cb)(const struct api_event *ev, void *userdata);

struct api_call_opts {
    const char *sock_path;
    const char *prog_name;
    uint32_t timeout_ms;
    bool timeout_explicit;
    bool stream;
    int send_fd;
    bool want_fd;
    api_event_cb on_event;
    void *on_event_ctx;
};

struct api_response {
    uint32_t req_id;
    uint32_t flags;
    int32_t err;
    int recv_fd;
    char *payload;
    size_t payload_len;
    bool ok;
    bool cancelled;
    bool stopped_by_cb;
    int signal_num;
    int exit_code;
};

int oronix_api_client_proto_version(void);
const char *api_resolve_sock(const char *override_sock);
void api_call_opts_init(struct api_call_opts *opts, const char *prog_name);
int api_call(const struct api_call_opts *opts, const char *method, const char *params_json, struct api_response *resp);
void api_response_free(struct api_response *resp);

/* ======================== SHARED CLI & IO HELPERS ======================== */

int api_write_all(int fd, const void *buf, size_t len);
int api_copy_fd_to_path(int src_fd, const char *dst_path, const char *prog_name);
char *api_read_stdin_all(size_t max_bytes, bool strip_trailing_eol, size_t *out_len);
char *api_join_args(int argc, char **argv, int start_idx, size_t *out_len);
bool api_parse_int64(const char *s, int64_t *out);
bool api_parse_double(const char *s, double *out);
const char *api_basename(const char *path);
const char *api_guess_mime(const char *path);
int api_print_response_data(const struct api_response *resp, bool raw, bool quiet_empty);
int api_print_clipboard_text(const struct api_response *resp);

/* ======================== MULTI-CALL ENTRYPOINTS ======================== */

extern const char *const k_oronix_termux_applets[];
extern const size_t k_oronix_termux_applet_count;

int oronix_api_main(int argc, char **argv);
int oronix_termux_compat_dispatch(const char *applet, int argc, char **argv);
int oronix_termux_is_compat_applet(const char *name);

#endif /* ORONIX_API_CLIENT_H */
