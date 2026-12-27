#define _POSIX_C_SOURCE 200809L

#include <stdio.h>
#include <string.h>
#include "api_client.h"

/* Stage 0 baseline stub; full native CLI implemented in Stage 1. */
int oronix_api_main(int argc, char **argv) {
    if (argc >= 2 && (strcmp(argv[1], "-V") == 0 || strcmp(argv[1], "--version") == 0)) {
        printf("oronix-api %s (protocol v%u)\n", ORONIX_API_TOOLS_VERSION, VAPI_PROTO_VER);
        return 0;
    }
    fprintf(stderr, "Usage: oronix-api <subcommand> [options]\n");
    return (argc >= 2 && (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0)) ? 0 : 2;
}
