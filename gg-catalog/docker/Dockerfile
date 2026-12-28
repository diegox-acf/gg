# syntax=docker/dockerfile:1

# ── Stage 1: build ─────────────────────────────────────────────────────────
# The builder runs natively and cross-compiles, so no platform needs emulation.
FROM --platform=$BUILDPLATFORM golang:1.25-alpine AS builder

ARG TARGETOS
ARG TARGETARCH

WORKDIR /src

# Cache module downloads as a separate layer
COPY go.mod go.sum ./
RUN go mod download

COPY . .

RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH \
    go build -ldflags="-s -w" -trimpath -o /bin/catalog ./cmd/catalog

# ── Stage 2: runtime ───────────────────────────────────────────────────────
FROM gcr.io/distroless/static-debian12:nonroot

COPY --from=builder /bin/catalog /catalog

EXPOSE 8080

ENTRYPOINT ["/catalog"]
