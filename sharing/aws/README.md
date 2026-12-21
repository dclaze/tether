# AWS signaling deployment candidate

This CDK stack implements the signaling-only protocol in
`../rendezvous-protocol.md`. It does not host screen content or offer TURN.
Native and agent clients must independently authenticate their private handoff,
authenticate encrypted SDP, and enforce explicit owner consent before attaching
or sending any screen track. The host must keep running independently of the
activity foreground state. None of those client behaviors is implemented here.

The public HTTP API invokes Lambda and stores bounded, encrypted messages in a
single DynamoDB table. The server-only rate-key is generated in Secrets Manager,
not embedded in clients. API Gateway supplies the client address for rate
limiting; client-supplied forwarding headers are not trusted. CDK configures a
2 request/second, burst 5 API throttle, Lambda reserved concurrency of 2, and
table maximum on-demand throughput of 20 reads and 10 writes per second. These
are service limits, not a hard account-wide spending cap or a denial-of-service
guarantee. At 2 requests/second for 30 days, API Gateway alone would receive
5.184 million requests, approximately $5.18 at the published $1/million first
tier before any applicable free tier; Lambda, DynamoDB, egress, logging and the
Secrets Manager secret (published example $0.40/month) are additional. Prices,
regions and free-tier eligibility vary. Configure an appropriate budget and
operational alerts before enabling public deployment.

Sources: https://aws.amazon.com/api-gateway/pricing/ and
https://aws.amazon.com/secrets-manager/pricing/.

EventBridge invokes physical cleanup every minute, with DynamoDB TTL as a slow
fallback. Logical expiry is enforced independently; if cleanup heartbeat is
absent or older than two minutes, creation of new rooms and messages fails
closed. An outage can still delay physical deletion of existing records, and
DynamoDB TTL and provider backups do not promise immediate physical erasure.
Alert on cleanup failure and verify idle-time deletion in the actual deployment.
Application log retention is one day; provider-side retention is not verified.

## Deployment

Doug selected profile `gimmickguy`, account `186480064992`, region
`us-east-1`. The existing account-wide CDK bootstrap and unrelated application
roles are not used.

The CDK owner-access stack `TetherSignalingGitHubAccess` creates the dedicated
HTTP API identity and dedicated IAM roles, including a CloudFormation execution
role limited to named signaling resources and this API ID. It creates no
routes. Its GitHub OIDC trust has the immutable repository IDs and
`tether-signaling-production-v2` environment. Verify that environment permits
deployments from main only and preserve the repository audience.

The manually dispatched `tether-signaling-deploy.yml` workflow synthesizes an inline CDK Lambda (the AWS Node runtime
provides SDK v3), then deploys the CDK-generated template using CloudFormation
and the dedicated execution role. It does not require assets, S3/CDK bootstrap,
or IAM changes from GitHub. The workflow requires an explicit dispatch on
main and verifies the expected issued OIDC subject. Set these repository
variables from owner-access stack outputs:

- `TETHER_SIGNALING_GITHUB_ROLE_ARN_V2` — GitHubDeployRoleArnV2
- `TETHER_SIGNALING_EXECUTION_ROLE_ARN` — ExecutionRoleArn
- `TETHER_SIGNALING_API_ID` — ApiId
- `TETHER_SIGNALING_AWS_ACCOUNT_ID` — 186480064992
- `TETHER_SIGNALING_AWS_REGION` — us-east-1
- `TETHER_SIGNALING_DEPLOY_ENABLED_V2` — true once configuration is verified

The retired `TetherSignalingGitHubRole` has explicit federation and
identity-policy denials to prevent stale deployment runs and existing sessions
from accessing AWS. The old deployment flag remains false. Do not reactivate it.

The API origin is the signaling stack ApiOrigin output. GET or HEAD /viewer
serves a session-independent generic browser shell bundled from the canonical
`viewer-web/` sources at synthesis. No database access or invitation is needed
to load the shell. The viewer will still need a private, viewer-specific
invitation fragment and host approval to receive the direct WebRTC data channel.
A query string is rejected; the fragment is parsed on the client. The one-response
HTML uses hash-based CSP and no-store caching, and shares the existing stage
throttle without introducing another public API route.

The same API exposes GET/HEAD `/.well-known/assetlinks.json` for the signed
Android preview (`chat.dclaze.tether.browser.jolt2`) and `/connect` as a
browser fallback for Android App Links. The association fingerprint
is verified from the anonymously downloaded preview APK. Neither endpoint
opens a session, reads the database or logs a fragment. Query strings are
rejected. The fallback's hash-CSP script validates the fragment shape, removes
it from the address bar, and uses a single explicit Open Tether gesture to
hand it directly to the Android Chrome package-targeted intent. It makes no
network requests. Unsupported browsers may be unable to launch the app.
The native app validates the invitation and requires explicit owner approval. Verify the live HTTPS
association and Android OS App Link state after deploying a signed build.

GET/HEAD `/AGENTS.md` serves the generic public agent guide, with the actual
local MCP adapter and machine SDK instructions. It takes no query string or
credentials, grants no access, and uses no database. Verify the guide from
the exact HTTPS origin after deployment before publishing its URL.

Verify actual synthetic
pairing, approval and encrypted offer/answer through the service, and check
physical room expiry. Direct production device connectivity requires a native
app build configured with that API origin and approval by its human host.

## Local verification

`npm ci` and `npm test` in this directory run CDK assertions. Set
`TETHER_TEST_DYNAMODB_ENDPOINT` to a local DynamoDB endpoint to additionally
exercise atomic joins, room limits and scheduled physical cleanup; the tests
reject non-loopback endpoints. `node --test sharing/rendezvous.test.mjs
sharing/rendezvous-browser.test.mjs` from the repository root tests the protocol
and an encrypted synthetic direct WebRTC data channel, not real screen sharing.
