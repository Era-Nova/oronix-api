#define _POSIX_C_SOURCE 200809L

#include <stdio.h>
#include <string.h>
#include "api_client.h"

static void print_tools_usage(FILE *out) {
    fprintf(out,
        "Usage:\n"
        "  oronix-api-tools <applet> [args...]\n"
        "  oronix-api <subcommand> [options]\n"
        "  termux-<applet> [options]\n"
        "\n"
        "Options:\n"
        "  -h, --help      Show this help and supported applets\n"
        "  -V, --version   Show version\n"
        "\n"
        "Supported applets (1 native + %zu termux-* compat):\n"
        "  oronix-api\n",
        k_oronix_termux_applet_count);
    for (size_t i = 0; i < k_oronix_termux_applet_count; i++) {
        fprintf(out, "  %s\n", k_oronix_termux_applets[i]);
    }
}

int main(int argc, char **argv) {
    const char *prog = (argc > 0 && argv[0]) ? api_basename(argv[0]) : "";

    if (strcmp(prog, "oronix-api") == 0) {
        return oronix_api_main(argc, argv);
    }
    if (oronix_termux_is_compat_applet(prog)) {
        return oronix_termux_compat_dispatch(prog, argc, argv);
    }

    if (argc < 2) {
        print_tools_usage(stderr);
        return API_EXIT_USAGE;
    }
    if (strcmp(argv[1], "-h") == 0 || strcmp(argv[1], "--help") == 0) {
        print_tools_usage(stdout);
        return API_EXIT_OK;
    }
    if (strcmp(argv[1], "-V") == 0 || strcmp(argv[1], "--version") == 0) {
        printf("oronix-api-tools %s (protocol v%u)\n", ORONIX_API_TOOLS_VERSION, VAPI_PROTO_VER);
        return API_EXIT_OK;
    }
    if (strcmp(argv[1], "oronix-api") == 0 || strcmp(argv[1], "api") == 0) {
        return oronix_api_main(argc - 1, argv + 1);
    }
    if (oronix_termux_is_compat_applet(argv[1])) {
        return oronix_termux_compat_dispatch(argv[1], argc - 1, argv + 1);
    }
    if (strcmp(argv[1], "list-applets") == 0) {
        return oronix_api_main(argc, argv);
    }

    /* Fall back to native oronix-api subcommands when invoked as oronix-api-tools <subcmd>. */
    return oronix_api_main(argc, argv);
}
