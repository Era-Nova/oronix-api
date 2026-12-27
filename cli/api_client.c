#define _POSIX_C_SOURCE 200809L

#include "api_client.h"

/* Stage 0 baseline stub; full SOCK_SEQPACKET + SCM_RIGHTS client implemented in Stage 1. */
int oronix_api_client_proto_version(void) {
    return (int)VAPI_PROTO_VER;
}
