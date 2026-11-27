ARG GO_BUILD_IMAGE=golang:1.26.0-alpine
FROM --platform=$BUILDPLATFORM ${GO_BUILD_IMAGE} AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY cmd ./cmd
ARG TARGETOS
ARG TARGETARCH
RUN GOOS=$TARGETOS GOARCH=$TARGETARCH CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/codex-remote-relay ./cmd/relay

FROM scratch
COPY --from=build /out/codex-remote-relay /codex-remote-relay
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/codex-remote-relay"]
