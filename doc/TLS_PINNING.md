# TLS pinning

The device already pins the server's **signing** key (`SERVER_PUBLIC_KEY`), so a
server that is not the real one cannot make it run a command. This document covers
the other half: pinning the **transport**, so that telemetry, terminal I/O and logs
cannot be read by a CA the system happens to trust.

Pinning is off when `TLS_PINS` is empty. That is deliberate — see the warning at the
end — so a release that wants it sets it explicitly.

## What is pinned

The SPKI (Subject Public Key Info) SHA-256 of the certificate on the cloud host,
which is what OkHttp's `CertificatePinner` takes. Pinning the SPKI rather than the
whole certificate means a reissue with the same key (a renewed certificate) keeps
working; only a new key needs a new pin.

## Computing the pin

```bash
openssl s_client -connect api.example.net:443 -servername api.example.net </dev/null 2>/dev/null \
  | openssl x509 -pubkey -noout \
  | openssl pkey -pubin -outform DER \
  | openssl dgst -sha256 -binary \
  | openssl enc -base64
```

That prints the base64 value; the pin is `sha256/<value>` (the prefix is optional in
`TLS_PINS`).

To confirm a pin before shipping it:

```bash
openssl s_client -connect api.example.net:443 -servername api.example.net </dev/null 2>/dev/null \
  | openssl x509 -pubkey -noout \
  | openssl pkey -pubin -outform DER \
  | openssl dgst -sha256 -binary \
  | openssl enc -base64
```

Run it against the live endpoint from the network the devices use, not from a
developer machine behind a proxy.

## Pins the server serves (no APK needed)

The build-time list is the bootstrap. For rotation without a release, the server
also serves its pins inside the **signed** config document, under `device.cloud`:

```
vv cloud
vvv stream /v1/device/<id>/stream
vvv hb 60s
vvv backoff 1s>30s
vvv tls_pin sha256/<base64>
```

That is safe to deliver over the channel it protects: the document is signed by the
server key the device already pins, so a MITM can read it but cannot change it. A
pin fetched *without* a signature would authenticate nothing.

Server side, set:

```bash
VYZORIX_TLS_PINS="sha256/AAAA...,sha256/BBBB..."
```

The agent persists what it verifies (`vyzorix.tls` preferences) and uses
build-time + server pins together on the next connection. A config that carries no
`tls_pin` leaves the runtime pins untouched, so an older server cannot silently
downgrade the device.

## Setting it at build time

The value is a comma-separated list, applied to the host of `CLOUD_BASE_URL`:

```bash
./gradlew assembleRelease -PtlsPins="sha256/AAAA...,sha256/BBBB..."
# or, for CI
export VYZORIX_TLS_PINS="sha256/AAAA...,sha256/BBBB..."
```

Both the connector's WebSocket/HTTP client and the FCM result reporter use it.

## Rotation

Pinning fails closed, and the device cannot fetch a new pin — the channel it would
fetch it over is the one that is failing. So rotate in two releases:

1. **Release N** ships both the current pin and the next key's pin. Both verify, so
   nothing changes for the fleet.
2. Swap the server certificate to the next key. Release N still connects.
3. **Release N+1** drops the old pin.

If a certificate is reissued with the same key, step 1 and 2 are unnecessary; the
existing pin keeps working.

## Warning

A wrong pin is an outage the server cannot repair remotely: every device that
installs it will refuse the connection and there is no channel left to correct it
except a new APK. Verify the pin against the live endpoint, and always ship the
overlap described above rather than a single pin for a key that is about to change.

The signing-key pin remains the control that prevents command injection; TLS
pinning is about confidentiality, so a misconfigured pin costs availability, not
authenticity.
