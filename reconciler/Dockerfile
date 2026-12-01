# The ledger reconciler (S2-02): one static binary on a distroless base, running as an unprivileged user.
# Build context is this directory:  docker build -t finguard-reconciler reconciler
FROM golang:1.27 AS builder
WORKDIR /src
ENV CGO_ENABLED=0 GOTOOLCHAIN=local
COPY go.mod go.sum ./
RUN go mod download
COPY cmd ./cmd
COPY internal ./internal
RUN go build -trimpath -ldflags="-s -w" -o /out/reconciler ./cmd/reconciler

# No shell, no package manager.
FROM gcr.io/distroless/static-debian13:nonroot AS runtime
COPY --from=builder /out/reconciler /reconciler
USER nonroot:nonroot
ENTRYPOINT ["/reconciler"]
