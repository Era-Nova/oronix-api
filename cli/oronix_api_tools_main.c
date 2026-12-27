#define _POSIX_C_SOURCE 200809L

#include <stdio.h>
#include <string.h>
#include "api_client.h"

static const char *base_name(const char *path) {
    if (!path) return "";
    const char *slash = strrchr(path, '/');
    return slash ? (slash + 1) : path;
}

int main(int argc, char **argv) {
    const char *prog = (argc > 0 && argv[0]) ? base_name(argv[0]) : "";
    if (strcmp(prog, "oronix-api") == 0) {
        return oronix_api_main(argc, argv);
    }
    if (oronix_termux_is_compat_applet(prog)) {
        return oronix_termux_compat_dispatch(prog, argc, argv);
    }
    if (argc >= 2 && (strcmp(argv[1], "-V") == 0 || strcmp(argv[1], "--version") == 0)) {
        printf("oronix-api-tools %s (protocol v%u)\n", ORONIX_API_TOOLS_VERSION, VAPI_PROTO_VER);
        return 0;
    }
    if (argc >= 2 && (strcmp(argv[1], "oronix-api") == 0 || strcmp(argv[1], "api") == 0)) {
        return oronix_api_main(argc - 1, argv + 1);
    }
    if (argc >= 2 && oronix_termux_is_compat_applet(argv[1])) {
        return oronix_termux_compat_dispatch(argv[1], argc - 1, argv + 1);
    }
    return oronix_api_main(argc, argv);
}
