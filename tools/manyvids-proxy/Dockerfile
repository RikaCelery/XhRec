# syntax=docker/dockerfile:1

FROM golang:1.23-bookworm AS build
RUN apt-get update \
    && apt-get install -y --no-install-recommends build-essential ca-certificates curl git make unzip \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY . /src/tools/manyvids-proxy
ENV AGORA_GO_SERVER_SDK_DIR=/src/agora-go-server-sdk
RUN /src/tools/manyvids-proxy/build.sh

FROM debian:bookworm-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl ffmpeg tini libstdc++6 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/tools/manyvids-proxy/bin/manyvids-proxy /app/manyvids-proxy
COPY --from=build /src/tools/manyvids-proxy/bin/native /app/native
ENV LD_LIBRARY_PATH=/app/native \
    MANYVIDS_PROXY_LISTEN=0.0.0.0:8091
EXPOSE 8091
USER 65534:65534
ENTRYPOINT ["/usr/bin/tini", "--", "/app/manyvids-proxy"]
