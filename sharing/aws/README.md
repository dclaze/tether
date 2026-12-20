# AWS signaling deployment candidate

This is an undeployed CDK implementation of the signaling-only protocol in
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

## Deployment gates

- Confirm the intended AWS account and region with the owner. Existing
  `gimmickguy` credentials authenticate to account `186480064992`, but that
  does not establish that it is the correct account for Tether.
- The account already has a GitHub OIDC provider. The CDK access stack defines
  a dedicated role scoped to the `tether-signaling-production` environment
  and the immutable IDs of `dclaze/tether`. GitHub's repository OIDC settings
  API reports `use_immutable_subject: true` and confirms that subject prefix;
  the full environment subject has not yet been observed in an issued token.
  The deployment workflow checks the actual issued subject and audience before
  asking AWS for credentials, without printing the token. AWS STS independently
  validates the token signature and trust. Other projects' roles must not be
  reused.
- A dedicated CDK bootstrap with qualifier `tethersig`, and a reviewed narrowly
  scoped CloudFormation execution policy, are still required. The existing
  `us-east-1` default bootstrap execution role has AdministratorAccess and must
  not be reused. Initial bootstrap and access-role deployment require a
  separately authorized AWS principal and owner coordination; neither has
  been performed. All provisioned infrastructure must remain CDK-managed.
- Protect the GitHub environment with reviewers and configure repository
  variables `TETHER_SIGNALING_GITHUB_ROLE_ARN`,
  `TETHER_SIGNALING_AWS_ACCOUNT_ID`, `TETHER_SIGNALING_AWS_REGION`, and
  `TETHER_SIGNALING_DEPLOY_ENABLED` only after the above gates are met. The
  environment does not currently exist; GitHub can otherwise create one
  without reviewer protection. No static AWS credentials belong in GitHub.
- The workflow verifies on pull requests and can deploy only by an explicit
  dispatch from `main` when the deployment variable is enabled. No GitHub
  deployment, public endpoint, cost alert, production
  cleanup, cross-network connection or physical-device test has been verified.

## Local verification

`npm ci` and `npm test` in this directory run CDK assertions. Set
`TETHER_TEST_DYNAMODB_ENDPOINT` to a local DynamoDB endpoint to additionally
exercise atomic joins, room limits and scheduled physical cleanup; the tests
reject non-loopback endpoints. `node --test sharing/rendezvous.test.mjs
sharing/rendezvous-browser.test.mjs` from the repository root tests the protocol
and an encrypted synthetic direct WebRTC data channel, not real screen sharing.
