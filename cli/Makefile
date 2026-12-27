CC ?= cc
CFLAGS ?= -std=c11 -O2 -Wall -Wextra -Werror
LDFLAGS ?=

BINS := oronix-api oronix-api-tools
TESTS := test_oronix_api
CORE_OBJS := api_client.o oronix_api.o termux_compat.o
MULTICALL_OBJS := $(CORE_OBJS) oronix_api_tools_main.o

.PHONY: all test clean

all: $(BINS)

api_client.o: api_client.c api_client.h jx_vapi_proto.h
	$(CC) $(CFLAGS) -c -o $@ api_client.c

oronix_api.o: oronix_api.c api_client.h jx_vapi_proto.h
	$(CC) $(CFLAGS) -c -o $@ oronix_api.c

termux_compat.o: termux_compat.c api_client.h jx_vapi_proto.h
	$(CC) $(CFLAGS) -c -o $@ termux_compat.c

oronix_api_tools_main.o: oronix_api_tools_main.c api_client.h jx_vapi_proto.h
	$(CC) $(CFLAGS) -c -o $@ oronix_api_tools_main.c

oronix-api: $(MULTICALL_OBJS)
	$(CC) $(CFLAGS) $(LDFLAGS) -o $@ $(MULTICALL_OBJS)

oronix-api-tools: $(MULTICALL_OBJS)
	$(CC) $(CFLAGS) $(LDFLAGS) -o $@ $(MULTICALL_OBJS)

test_oronix_api: test_oronix_api.c $(CORE_OBJS) api_client.h jx_vapi_proto.h
	$(CC) $(CFLAGS) -pthread $(LDFLAGS) -o $@ test_oronix_api.c $(CORE_OBJS)

test: $(BINS) $(TESTS)
	./test_oronix_api

clean:
	rm -f $(BINS) $(TESTS) *.o
