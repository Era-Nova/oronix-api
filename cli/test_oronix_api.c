#define _POSIX_C_SOURCE 200809L

#include <stdio.h>
#include "api_client.h"
#include "jx_vapi_proto.h"

/* Stage 0 baseline test; expanded in Stage 1 with live SOCK_SEQPACKET + SCM_RIGHTS mock server. */
int main(void) {
    if (sizeof(struct vapi_msg_hdr) != 24U) {
        fprintf(stderr, "FAIL: vapi_msg_hdr size != 24\n");
        return 1;
    }
    if (VAPI_MAGIC != 0x41504931U || VAPI_PROTO_VER != 1U) {
        fprintf(stderr, "FAIL: unexpected VAPI magic/version\n");
        return 1;
    }
    printf("Stage 0 CLI header sanity PASS\n");
    return 0;
}
