#!/usr/bin/env node
"use strict";

const crypto = require("node:crypto");
const { parseArgs } = require("node:util");

function b64url(input) {
  return Buffer.from(input)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

function signJwt(payload, secret) {
  const header = { alg: "HS256", typ: "JWT" };
  const signingInput = `${b64url(JSON.stringify(header))}.${b64url(JSON.stringify(payload))}`;
  const signature = b64url(
    crypto.createHmac("sha256", secret).update(signingInput).digest("base64")
  );
  return `${signingInput}.${signature}`;
}

function printHelp() {
  console.log(`Mint a static sync token (JWT) for a self-hosted Logseq sync server.

The token is accepted verbatim by a server configured with DB_SYNC_STATIC_TOKENS,
so no external IdP (Cognito) is required. Add the printed token to
DB_SYNC_STATIC_TOKENS (comma-separated for multiple users) and paste it into the
Logseq settings "Sync Token" field.

Usage:
  node worker/scripts/make_static_sync_token.js --username <username> [--email <email>]
  node worker/scripts/make_static_sync_token.js --username alice --email alice@example.com

Options:
  --username <name>    Required. Sets the cognito:username / preferred_username claim.
  --email <email>      Sets the email claim.
  --sub <uuid>         Sets the sub (user id) claim. Defaults to a fresh random UUID.
  --days <n>           Token lifetime in days. Defaults to 36500 (100 years).
  --secret <secret>    HS256 signing secret. The signature is not verified by the
                       server, so any value works. Defaults to a fixed dev secret.
  --print-env          Also print a DB_SYNC_STATIC_TOKENS=... line for the server.
  --help               Show this message.
`);
}

function main() {
  const { values } = parseArgs({
    allowPositionals: false,
    options: {
      username: { type: "string" },
      email: { type: "string" },
      sub: { type: "string" },
      days: { type: "string" },
      secret: { type: "string" },
      "print-env": { type: "boolean" },
      help: { type: "boolean" },
    },
  });

  if (values.help) {
    printHelp();
    return;
  }

  if (!values.username) {
    console.error("error: --username is required");
    printHelp();
    process.exit(1);
  }

  const now = Math.floor(Date.now() / 1000);
  const days = values.days ? Number(values.days) : 36500;
  if (!Number.isFinite(days) || days <= 0) {
    console.error("error: --days must be a positive number");
    process.exit(1);
  }

  const secret = values.secret ?? "logseq-static-sync-token";
  const sub = values.sub ?? crypto.randomUUID();

  const payload = {
    sub,
    "cognito:username": values.username,
    preferred_username: values.username,
    username: values.username,
    email: values.email ?? "",
    email_verified: Boolean(values.email),
    iat: now,
    exp: now + Math.floor(days * 24 * 60 * 60),
  };

  const token = signJwt(payload, secret);

  console.log(token);
  if (values["print-env"]) {
    console.error(`\n# Add to the server environment (comma-separate multiple users):\nDB_SYNC_STATIC_TOKENS=${token}`);
  }
}

main();
