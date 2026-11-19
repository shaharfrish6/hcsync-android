# Local signed webhook fixture

No packages required: Node and Python receivers use their standard libraries.
From the repository root, set `HCSYNC_WEBHOOK_SECRET` to the same local test
secret in both terminals. Run either receiver:

```sh
export HCSYNC_WEBHOOK_SECRET=whsec_local_test
node examples/webhooks/receiver.mjs
# Or: python3 examples/webhooks/receiver.py
```

Then send the bundled synthetic fixture from another terminal:

```sh
export HCSYNC_WEBHOOK_SECRET=whsec_local_test
node examples/webhooks/send-fixture.mjs
# Optional first argument: receiver URL (default http://127.0.0.1:3000/hcsync)
```

The sender signs the exact fixture file bytes, including its trailing newline.
As in `src/core.ts`, `x-hcsync-timestamp` is Unix seconds and
`x-hcsync-signature` is lowercase hex HMAC-SHA256 with the webhook secret over
`timestamp + "." + raw body`. Verify before parsing JSON; never reserialize it.
Both examples reject timestamps more than 300 seconds in the past or future
and use constant-time signature comparison. Keep clocks synchronized.

These receivers acknowledge fixtures without storing or processing them. For
production, add TLS hosting and durable enqueueing before returning 2xx, handle
deletion events, and deduplicate event IDs. The age check limits replay time;
it does not prevent duplicate deliveries within that window. Test events may
have no ID. Do not expose your webhook secret in client code or logs.

`npm test` checks cursor export and both receivers' signature verification,
including altered body and stale timestamp rejection.
