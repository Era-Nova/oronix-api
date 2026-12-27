#ifndef ORONIX_API_CLIENT_H
#define ORONIX_API_CLIENT_H

#include <stddef.h>
#include <stdint.h>
#include "jx_vapi_proto.h"

#define ORONIX_API_TOOLS_VERSION "1.0.0"

int oronix_api_main(int argc, char **argv);
int oronix_termux_compat_dispatch(const char *applet, int argc, char **argv);
int oronix_termux_is_compat_applet(const char *name);

#endif /* ORONIX_API_CLIENT_H */
