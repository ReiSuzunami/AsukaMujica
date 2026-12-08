FROM golang:1.27.2-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/lt-server ./cmd/lt-server

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/lt-server /lt-server
EXPOSE 18080/tcp 3478/udp
ENTRYPOINT ["/lt-server"]
