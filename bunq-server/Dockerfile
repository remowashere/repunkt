# repunkt-bunq: static Go binary (standard library only), small runtime image.
FROM golang:1.27-bookworm AS build
WORKDIR /src
COPY go.mod ./
COPY *.go ./
RUN CGO_ENABLED=0 go build -buildvcs=false -trimpath -ldflags "-s -w" -o /repunkt-bunq .

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /repunkt-bunq /repunkt-bunq
USER nonroot
ENV BANK_DATA=/data BANK_LISTEN=:8172 BANK_BUNQ_KEY_FILE=/run/bunq.key
VOLUME /data
EXPOSE 8172
ENTRYPOINT ["/repunkt-bunq"]
CMD ["serve"]
