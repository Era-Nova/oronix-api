#define _POSIX_C_SOURCE 200809L

#include <stdio.h>
#include <string.h>
#include "api_client.h"

/* Stage 0 baseline stub; 24 termux-* compat applets implemented in Stage 1. */
int oronix_termux_is_compat_applet(const char *name) {
    if (!name) return 0;
    return strncmp(name, "termux-", 7) == 0;
}

int oronix_termux_compat_dispatch(const char *applet, int argc, char **argv) {
    (void)argc;
    (void)argv;
    fprintf(stderr, "%s: Stage 0 stub\n", applet ? applet : "termux-api");
    return 2;
}
