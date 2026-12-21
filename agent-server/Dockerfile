# repunkt-agent: static Go binary (standard library + the Anthropic Go SDK), small runtime image.
FROM golang:1.27-bookworm AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY *.go ./
RUN CGO_ENABLED=0 go build -buildvcs=false -trimpath -ldflags "-s -w" -o /repunkt-agent .

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /repunkt-agent /repunkt-agent
USER nonroot
ENV AGENT_DATA=/data AGENT_LISTEN=:8173 AGENT_ANTHROPIC_KEY_FILE=/run/anthropic.key
VOLUME /data
EXPOSE 8173
ENTRYPOINT ["/repunkt-agent"]
CMD ["serve"]
