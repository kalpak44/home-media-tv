# A static binary on scratch: no shell, no package manager, nothing to patch but Go itself.
FROM golang:1.25-alpine AS build
WORKDIR /src
COPY go.mod ./
COPY *.go ./
ARG VERSION=dev
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w -X main.version=${VERSION}" -o /media-server .

FROM scratch
COPY --from=build /media-server /media-server
# Keeps the heap small on a shared host; the Go runtime collects harder near this limit.
ENV MEDIA_ROOT=/media LISTEN=:8080 GOMEMLIMIT=48MiB
USER 65534:65534
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s CMD ["/media-server", "-healthcheck"]
ENTRYPOINT ["/media-server"]
