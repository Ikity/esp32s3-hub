#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p ../dist
go test ./...
export CGO_ENABLED=0
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags="-s -w" -o ../dist/esp32s3hub-client.exe .
GOOS=linux GOARCH=amd64 go build -trimpath -ldflags="-s -w" -o ../dist/esp32s3hub-client-linux-amd64 .
