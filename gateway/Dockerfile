# mp02-gateway: static Go binary (olm via goolm, pure Go), small runtime image.
FROM golang:1.27-bookworm AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY *.go ./
RUN CGO_ENABLED=1 go build -tags goolm,netgo,osusergo -buildvcs=false -trimpath -ldflags "-s -w -linkmode external -extldflags -static" -o /mp02-gateway .

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /mp02-gateway /mp02-gateway
USER nonroot
ENV MP02GW_DATA=/data MP02GW_LISTEN=:8090
VOLUME /data
EXPOSE 8090
ENTRYPOINT ["/mp02-gateway"]
CMD ["serve"]
