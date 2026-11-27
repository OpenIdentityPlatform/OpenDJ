# How-to:

Build the Docker image with BuildKit enabled so the keystore validator can be compiled on the build host.

```bash
docker build -t openidentityplatform/opendj .
```

Run OpenDJ with a named volume at `/opt/opendj/data` so the instance can be reused when you
replace the container.

```bash
docker run -d -p 1389:1389 -p 1636:1636 -p 4444:4444 --name opendj \
  -v opendj-data:/opt/opendj/data openidentityplatform/opendj
```

## Windows containers

The native `windows/amd64` image uses `windows` for the latest Windows release and
`<version>-windows` for a specific release. Both tags are available on Docker Hub and GHCR.
The image uses Windows Server Core LTSC 2022 and requires Docker in Windows container mode
on a compatible host. See the [Windows container compatibility matrix](https://learn.microsoft.com/en-us/virtualization/windowscontainers/deploy-containers/version-compatibility).

Set `ROOT_PASSWORD` in your PowerShell environment for the first start. Replace `<version>`
with the OpenDJ release version.

```powershell
docker run -d --name opendj --env ROOT_PASSWORD -p 1389:1389 -p 1636:1636 -p 4444:4444 `
  --mount 'type=volume,source=opendj-data,target=C:\opendj\data' `
  openidentityplatform/opendj:<version>-windows
```

The Windows image initializes a single server and creates the base entry for `BASE_DN`
(`dc=example,dc=com` by default). `ROOT_USER_DN` defaults to `cn=Directory Manager`.
`PORT`, `LDAPS_PORT` and `ADMIN_PORT` set the initial listener ports. Reuse the named volume
and its listener port settings when replacing the container at the same version. The health
check searches the root DSE over LDAPS. The replication, automatic upgrade and mounted
certificate options below apply to the Linux images.

## Health check

The image reports itself `healthy` once the server answers on `LDAPS_PORT` *and* the whole
bootstrap has succeeded - the instance, the `userRoot` backend over `BASE_DN`, whatever
`ADD_BASE_ENTRY` and `SAMPLE_DATA` asked to be imported into it, and, where replication is
asked for, the join of the replication topology (see [Replication](#replication)). Waiting
for that status is therefore enough before the first search of what the bootstrap was told
to create. To try the following example, start with an empty `opendj-data` volume.

```bash
docker run -d --name opendj -v opendj-data:/opt/opendj/data \
  -e ADD_BASE_ENTRY=--addBaseEntry openidentityplatform/opendj
timeout 5m bash -c 'until [ "$(docker inspect -f "{{.State.Health.Status}}" opendj)" = healthy ]; do sleep 5; done'
```

In Compose the same is `depends_on: { opendj: { condition: service_healthy } }`. Note that
without `ADD_BASE_ENTRY` nothing creates the base entry, so `BASE_DN` is an empty suffix on
a healthy container - the health check itself searches the root DSE, which every instance
serves whatever it was set up to hold.

The health check does not bind as the root user: `ROOT_PASSWORD` is only the initial root
password, and a probe binding with it would turn the container `unhealthy` once that password
is changed. It reads the root DSE anonymously instead. An instance that rejects
unauthenticated requests (`reject-unauthenticated-requests:true`) answers that search with
`53 (Unwilling to Perform)`; for such an instance set `HEALTHCHECK_BIND_DN` to an account the
probe may bind as and `HEALTHCHECK_BIND_PASSWORD_FILE` to a file in the container holding its
password - the probe reads it from there, so it never shows on a command line:

```bash
docker run -d --name opendj -v opendj-data:/opt/opendj/data \
  -v /path/to/secrets:/var/secrets/healthcheck:ro \
  -e HEALTHCHECK_BIND_DN="uid=monitor,ou=people,dc=example,dc=com" \
  -e HEALTHCHECK_BIND_PASSWORD_FILE=/var/secrets/healthcheck/password \
  openidentityplatform/opendj
```

Images before this one probed as the root user, so an existing instance that rejects
unauthenticated requests was healthy with them. Started on this image without these two
variables, the same instance is probed anonymously and turns `unhealthy` although it serves:
set them before the upgrade.

The server answering is not enough on a first start: the bootstrap starts the server, and
once it is done that server is stopped and started again in the foreground, so a client
that only waits for the port can have its first requests fail in between.

A bootstrap that imports `SAMPLE_DATA` can take minutes on a small container, which is what the
start period allows for. If bootstrap fails, check `docker logs`. The volume retains
`.bootstrap-pending` until bootstrap succeeds. If `/opt/opendj/data/config` is absent, the
next start retries bootstrap after you correct the cause.

If the directory and marker both exist, the next start attempts to open the server for
recovery. The image first upgrades the instance if needed. If the server starts, the
container stays `unhealthy` and replication join stays paused until bootstrap is complete.

If the container remains running, finish setup by hand, then remove the marker and restart.

```bash
docker exec opendj rm /opt/opendj/data/.bootstrap-pending
docker restart opendj
```

If the container exits, for example because `config.ldif` is missing, keep it stopped and
open a temporary shell from the same image. Use `--volumes-from opendj` if the original
container has a mount at `/opt/opendj/data`. If its data is in the writable layer, follow the
[upgrade guide to copy the instance to a new volume](../../opendj-doc-generated-ref/src/main/asciidoc/install-guide/chap-upgrade.adoc#upgrade-docker).
For the copied instance, set the mount option in the command below to
`-v opendj-data:/opt/opendj/data`, using the name of the new volume.

```bash
opendj_image=$(docker inspect --format '{{.Image}}' opendj)
docker run --rm -it --volumes-from opendj --workdir /opt/opendj \
  --entrypoint /bin/sh "$opendj_image"
```

In the temporary shell, run `printf '%s\n' /opt/opendj/data > instance.loc` and finish setup.
If OpenDJ started in the temporary container, run `./bin/stop-ds --noPropertiesFile` there
and wait for it to succeed. Then remove `/opt/opendj/data/.bootstrap-pending` and exit the
shell. If you shared the original data mount, run `docker start opendj` from the host. If
you copied the instance, rename the original container to free its name. Create a replacement
container from the same image with the original settings and the new data volume.

A volume configured for background join then joins and takes the data of the topology as
on its first start. You can also discard the incomplete volume and start over.

Started over an instance of an older version, the container runs `upgrade --no-prompt --force`
before the server: the upgrade tasks that take long, such as verifying or rebuilding indexes,
are performed then, since nobody is there to run them afterwards. On a large instance they can
take longer than the start period, so the container may report `unhealthy` until the upgrade
is over; `docker logs` shows which task is running.

The volume carries `.upgrade-pending` until the upgrade and its post-upgrade tasks complete.
The next start retries an upgrade that failed before recording the new version. If it failed
or was interrupted after recording the version, the next start attempts to open the server
for recovery and the container stays `unhealthy`.

Check `/opt/opendj/data/logs/upgrade.log` for outstanding work. An interruption can leave base
DNs absent from the log. For the DN equality index check, list enabled pluggable backends,
base DNs, and equality-indexed attributes from `/opt/opendj/data/config/config.ldif`. Resolve
their effective equality rules using the instance schema in `/opt/opendj/data/config/schema/`,
including rules inherited through `SUP`. Check indexes that use `distinguishedNameMatch` or
`uniqueMemberMatch`.

With the server stopped, require `Valid=true` in `backendstat show-index-status` and a
successful `verify-index --countErrors` for each affected index and base DN. Rebuild invalid
or inconsistent indexes and repeat both checks. Remove the marker and start the container
only after all outstanding tasks are complete. Restore the pre-upgrade backup if you cannot
identify all the affected indexes or complete the outstanding work. [Docker upgrade and recovery procedure](../../opendj-doc-generated-ref/src/main/asciidoc/install-guide/chap-upgrade.adoc#upgrade-docker)

The server runs as PID 1 of the container, and a JVM does not reap the processes left
behind to it - those of a health check that ran past its timeout, say. Run the container
with `docker run --init` (`init: true` in Compose) to put a PID 1 in front of the server
that reaps them and passes SIGTERM on to it.

## Replication

With `OPENDJ_REPLICATION_TYPE=simple`, the container joins its replication topology in the
background, next to the running server, on every start - not as a step of the first
bootstrap, so a join that could not complete is tried again on the next start, and
membership that changed while no container ran is repaired. `REPLICATION_PEERS` lists every
server of the topology by DNS name, comma separated; all of them share `BASE_DN`,
`ROOT_USER_DN`, `ROOT_PASSWORD`, `ADMIN_PORT` and `REPLICATION_PORT`. A Kubernetes
StatefulSet derives the list from its ordinals
(`<sts>-0.<headless svc>,…,<sts>-N-1.<headless svc>`), so it needs no registry; plain
`docker run` passes the container names, each container started with `--hostname` equal to
its `--name` (or with `MYHOSTNAME` set to it). `MASTER_SERVER` keeps working as a
one-element list, and may name the master by an address or an `/etc/hosts` alias as before:
the master recognises itself by those as well.

A server recognises itself in the list by a name that equals its `hostname -f`, or that is
its `hostname -f` cut at a dot (or the other way round) - a pod whose FQDN is
`<sts>-N.<headless svc>.<namespace>.svc.cluster.local` is listed as
`<sts>-N.<headless svc>` - and by one of its own addresses or a name `/etc/hosts` gives one
of them (an `--add-host` or a `hostAliases` entry for itself). Names are compared whole:
`opendj-1` is not `opendj-10`, and `opendj-0.opendj.east` is not `opendj-0.opendj.west`.
List DNS names rather than addresses in `REPLICATION_PEERS`: the servers register in
`cn=admin data` by name, and a server listed by address alone would be taken for one that
left the topology and removed from it (see below). A server registered by an address - a
master that `MASTER_SERVER=<address>` named, which its replicas registered under that address
- is never removed that way, as nothing tells it from a listed name: moving such a topology
to a `REPLICATION_PEERS` of names keeps the master, and once it really is gone, it is
removed by hand.

The join decides from what is there, not from an exit code: this server is a member once
its configuration holds the replication domain for `BASE_DN` (a `replication` server: its
replication server, see [Server roles](#server-roles)) and it is registered in
`cn=admin data`. Until then it runs `dsreplication enable` through the listed peers,
`REPLICATION_RETRY_COUNT` times every `REPLICATION_RETRY_INTERVAL` seconds, each enable
bounded by `REPLICATION_ATTEMPT_TIMEOUT` seconds, and the container reports itself healthy
only once the join succeeded and the volume holds the data of the topology - across
restarts too. A server whose volume holds that data is ready as soon as it serves, without
waiting for its peers or for its join, so a whole cluster restart does not deadlock under
`OrderedReady`, and a changed root password does not keep it unready either (the join,
which binds with `ROOT_PASSWORD`, then only logs that it cannot).

A volume the container bootstraps is marked before the bootstrap starts, and initialized
from the topology once the join succeeds, whether or not `BASE_DN` already holds entries - so
a bootstrap that failed or was killed half-way is initialized as well, never taken for data
of the topology: every fresh volume holds what
`ADD_BASE_ENTRY` or `SAMPLE_DATA` imported, which says nothing about which server holds
the data of the topology. `dsreplication initialize` is a full import of `BASE_DN` and runs
without a bound unless `REPLICATION_INITIALIZE_TIMEOUT` sets one. Each server publishes to
its peers whether its volume still waits for that data (`pending`) or holds it (`ready`, or
`rejoining` while its replication is taken down to be enabled anew, see below), in the local
entry `cn=Docker Join,cn=config`, and a server joins only through a ready one - a pending
server initializes from it as well. So servers may start together - Compose, or a StatefulSet with
`podManagementPolicy: Parallel` - without any of them taking the bootstrap data of another
fresh one for the topology's. Servers whose enables involve the same server take turns: two
`dsreplication enable` runs through one server at once leave the loser a member only in
part, for good. The turn is the entry `cn=Docker Join Lock,cn=config`, which a join adds
before its enable on the peer it enables through and on its own server, and removes after
it; one left behind by a killed join is taken over once it is older than
`REPLICATION_ATTEMPT_TIMEOUT` plus a minute, or at once by a later join of the server that
left it. A join that finds a turn taken tries the next peer, and waits a random part of
`REPLICATION_RETRY_INTERVAL` on top of it between rounds, so two joins that each hold the
other's turn do not keep meeting. Only the first entry of `REPLICATION_PEERS` may decide that
there is no topology yet and seed it with its own data: at once when every other peer
answers and waits for data as well, or once its retries are exhausted without any peer
that could hold the data answering - a ready or rejoining one, a server of an earlier image that
publishes no state but replicates `BASE_DN`, or one that refuses the bind with
`ROOT_PASSWORD` (only a server past its bootstrap has another root password). The residual risk of that rule: with every other server
down *and* the volume of the first peer lost, the first peer seeds an empty topology and the
others initialize from it; keep backups accordingly. A volume that joined but whose
initialize never completed keeps waiting for a ready peer on every start, so under
`OrderedReady` a `-0` in that state stays unready until a peer that holds the data is
started by hand - which is where its data has to come from anyway.

With `REPLICATION_PEERS` set explicitly, a joined server also removes every server that is
registered in the topology but no longer listed: its entries in `cn=admin data` and its values
in every local replication server list - those of `BASE_DN`, and of `cn=schema` and `cn=admin
data`, which `dsreplication enable` replicates next to it. A scale-down therefore needs no
`preStop` hook - `dsreplication disable` on termination would take the server out on every
rolling restart, and cannot clean up a server that is already gone. It also adds every listed
peer registered in the topology that runs a replication server to the local lists that lack it,
so joins that ran at the same time cannot leave two replication servers that know nothing of
each other. A peer that does not answer whether it runs one is left for a later start, as a
`directory` server put into a list would stay there for good; a replication server left out
adds this server to its own lists when it starts. With only `MASTER_SERVER` set nothing is
removed or added, so servers joined by hand stay.

A server that was removed this way and is scaled up again on the volume it kept still holds
the data and its replication configuration, but no peer registers it any more, and
`dsreplication enable` would not register it again. Its join takes its replication
configuration down and enables it anew, and from that moment until the enable has registered
it again its clients may not write: writes it took meanwhile would replicate nowhere. The
backend of `BASE_DN` is set to `writability-mode: internal-only` before anything changes -
writes of clients are refused with `Unwilling to Perform`, replication and `dsreplication`
still write - and set back to `enabled` once the server rejoined; a backend that was not
`enabled` before is left as it is. Throughout, the container does not report itself healthy,
across restarts too, and the server publishes `rejoining`, so no peer joins or initializes
through it. It enables only through a peer that publishes `ready`, never through another one
that rejoins or waits for the data: two such servers would register only each other and
serve a topology of their own beside the survivors. The health status itself turns
`unhealthy` only after the probe's retries (a readiness probe after its failure threshold),
which is why the writes are refused rather than left to the health check. A join that gives
up leaves the server unhealthy and read-only until a later start rejoins it. A container
started on such a volume without the replication environment runs no join, reports itself
healthy and logs that the backend may still refuse writes: its `writability-mode` is then
the operator's to set back to `enabled`. It takes the replication down only when at least one peer
that replicates `BASE_DN` answered and none of them registers it - a peer that cannot be
asked decides nothing - or when the peers register it but its own `cn=admin data` does not.
An enable that stopped half-way leaves that state behind (its initialize of `cn=admin data`
failed, say): `BASE_DN` is replicated, and every later enable only reports it as replicated
already, without registering the server where it is missing.

Bootstrap LDAP reads share one Java process to avoid starting a JVM for every search.
Each search opens a fresh connection and reads the current configuration or registrations;
responses are not cached across topology changes. If the worker exits or cannot answer within
`REPLICATION_ATTEMPT_TIMEOUT`, the join falls back to the regular `ldapsearch` command.
Set `JOIN_SEARCH_REUSE=0` to use that command for every read. With `JOIN_TIMING=1`,
`join-search` records the duration inside the worker alongside the enclosing bootstrap timings.

### Server roles

`REPLICATION_ROLE` sets the part a server of `simple` takes in its topology:

| Value | Server |
|---|---|
| `combined` (default) | a directory server with a replication server of its own |
| `directory` | a directory server without a replication server, which connects to those of its peers |
| `replication` | a replication server only: it holds no data, and its bootstrap creates no backend for `BASE_DN` and loads no entries |

Every role is listed in the same `REPLICATION_PEERS`, so that each server can reach every other
one. Only the first entry that holds data - `combined` or `directory` - may seed the topology:
`replication` servers listed ahead of it are passed over, by the role they publish, and until
each of them has published one the server after them does not seed. A `replication` server
publishes `pending` until it is a member, then `ready`, and on later starts `rejoining` until
it is found a member again; it is never initialized and never seeds. Joining through another
`replication` server, it needs a server that holds the data to be up as well: `dsreplication`
finds `BASE_DN` on the servers of the topology it reaches, and until one answers the join tries
again. A `directory` server joins only a topology that has a replication server: it does not
enable with a `directory` peer that no replication server joined yet, logs that, and tries the
next peer or the next round. Each side of an enable is given its own role, the peer's read from
the peer, so a server that joins through a `directory` server never hands it a replication
server - unless that server runs an image from before roles, whose join gives every peer one:
move every server to an image with roles before any of them takes another role than `combined`.
For a controlled scale-out after removing an RS endpoint from every directory server,
`REPLICATION_RECOVER_FROM_RS=1` on the returning `replication` server enables recovery through
ready RS peers only. It joins the administrative topology without adding its endpoint to
existing directory servers' `BASE_DN` lists, so the RS mesh can first transfer retained
changelog history. Missing or unreadable RS peers are retried; this mode never falls back to
a directory peer. The controller must verify history catch-up before restarting directory
servers with the expanded peer list. `ready` still means membership, not completed history
transfer. This mode does not repair pre-existing history gaps or protect an endpoint still
listed on live directory servers. It is off by default; ordinary bootstrap keeps configuring
the directory servers' endpoint lists as before.

Roles may be mixed - `combined` servers with additional `directory` ones, say. Separate
replication servers on Kubernetes take two StatefulSets, one per role, with one
`REPLICATION_PEERS` that lists the pods of both, the directory servers first:

```
REPLICATION_PEERS=ds-0.ds,ds-1.ds,ds-2.ds,ds-3.ds,rs-0.rs,rs-1.rs
```

The role is set when the volume is set up, and recorded on it (`.replication-role` in the
data directory); a `replication` server is set up without a backend for `BASE_DN`. A later
start with another `REPLICATION_ROLE` keeps the role the volume has and logs that it does: a
`replication` server takes an empty volume. A volume set up by an image before roles is read
on its first start under this one - a replication server without a domain is the replication
server of `srs` when `REPLICATION_ROLE=replication` says so - and its role recorded then.
Without `REPLICATION_PEERS` (or `MASTER_SERVER`) there is no join, and `REPLICATION_ROLE` is
ignored; a value that is not one of the three fails the bootstrap of a new volume, and ends
the join of a volume set up by an image before roles; on a volume that records its role it
is logged, and the role stands. The replication servers keep the changes of the topology,
not its data: should every server that holds data lose its volume, replace the volumes of
the replication servers as well, as the first peer that holds data seeds a new topology only
once no other peer is ready.

The one-shot types `srs`, `sdsr` and `rg` keep their previous behaviour - they run once,
during the first bootstrap only - and are deprecated in favour of `simple`: what `srs` builds
is `simple` with `REPLICATION_ROLE=replication` for the replication server and `directory` for
the others, and `sdsr` is `directory` servers next to `combined` ones. Their `MASTER_SERVER`
does not carry over as it is: under `simple` it becomes the only peer, and the replication
server of `srs` holds no data to seed the topology with - list every server in
`REPLICATION_PEERS` instead. The replication server of `srs` keeps
its role under `simple` when it is started with `REPLICATION_ROLE=replication`, together with
the backend that the bootstrap of an image before this one created on every server: it holds
what that bootstrap loaded, and is not replicated. Like `simple`,
they need one `ADMIN_PORT` and one `REPLICATION_PORT` on every server: the tools reach the
master on the ports of the container they run in (images before this one used 4444 and
8989 on both sides, whatever the container was set up with). With
`OPENDJ_REPLICATION_TYPE=srs`, start the directory server replicas one at a time, each
once the previous one is healthy: every replica pushes its data to the replicas connected
at that moment, and one that is restarting at the end of its own first start misses it.

## Certificates

With the default `OPENDJ_SSL_OPTIONS` the instance serves LDAPS and StartTLS with a
self-signed certificate from `config/keystore`, whose password is in `config/keystore.pin`.
To serve your own certificate, mount a directory holding a `keystore` (JKS or PKCS12) and
its `keystore.pin` at `SECRET_VOLUME`, and a `truststore` next to them if clients present
certificates. With `--generateSelfSignedCertificate` setup binds the connection handlers to
no alias, even when a `--certNickname` is given as well, so the key entry of the keystore
may have any alias. Only when `OPENDJ_SSL_OPTIONS` sets up a keystore of its own
(`--useJavaKeystore`, `--usePkcs12keyStore`) with a `--certNickname` does the key have to be
under that alias:

```bash
docker run -d --name opendj -v opendj-data:/opt/opendj/data \
  -v "$PWD/secrets":/var/secrets/opendj:ro openidentityplatform/opendj
```

Every `key*` and `trust*` file of that directory is copied into `/opt/opendj/data/config`
before the server starts - on the first start and on every later one, so a certificate
renewed on the volume reaches an instance kept on a persistent volume. While the server
runs, the directory is checked again every `SECRET_VOLUME_REFRESH` seconds and a changed
file is copied again. The server loads a copied keystore or truststore on the next TLS
handshake, so a renewed certificate is served without a restart, a new password in
`keystore.pin` or `truststore.pin` included; connections already open keep the certificate
they were set up with. While it runs, the server takes a renewed keystore only if it holds
its key under an alias the previous one used as well - cert-manager keeps the alias from
one renewal to the next. A keystore with only new aliases is served from the next restart,
and until then the server logs that it could not load it. So does a keystore caught by a
handshake between its copy and that of its `.pin` file, until the second file is copied as
well. The administration connector uses a separate keystore described below.

On Kubernetes, the PEM files of a `kubernetes.io/tls` Secret cannot be used as they are:
OpenDJ reads keystores, not PEM. cert-manager can add a PKCS12 keystore to the Secret it
issues, and a projected volume mounts it under the names above:

```yaml
# the Certificate
spec:
  secretName: opendj-tls
  keystores:
    pkcs12:
      create: true
      passwordSecretRef: { name: opendj-keystore-password, key: password }
---
# the pod template of the StatefulSet
volumes:
  - name: secrets
    projected:
      sources:
        - secret:
            name: opendj-tls
            items: [{ key: keystore.p12, path: keystore }]
        - secret:
            name: opendj-keystore-password
            items: [{ key: password, path: keystore.pin }]
containers:
  - name: opendj
    volumeMounts:
      - { name: secrets, mountPath: /var/secrets/opendj, readOnly: true }
```

Mount the volume as a whole, not with `subPath`: Kubernetes does not update files mounted
with `subPath` when the Secret changes.

### Administration connector certificate

For the default administration connector configuration (port 4444), mount both of these
files at `SECRET_VOLUME`. The image leaves the persisted files in place when the instance
uses a custom administration key manager, keystore configuration, or certificate nickname.
If startup configuration changes are queued in `config-changes.ldif`, the image defers
installation. A later refresh or restart checks the resulting configuration.

- `admin-keystore` is a JKS or PKCS12 keystore containing the private key and its
  certificate chain. Use the default alias `admin-cert` and include the DNS names that
  administrative clients use in the certificate's subject alternative names.
- `admin-keystore.pin` contains the keystore password on its first line. Use that
  password for every private key entry in the keystore.

Before the server starts, the image verifies that the PIN opens the keystore and its
private keys, and that `admin-cert` has a signing key and a matching certificate whose
usage permits TLS server authentication.
It installs the validated pair in `/opt/opendj/data/config` with mode 0600 on both
fresh and reused volumes. If the mounted pair fails validation, the image logs a
warning and keeps the current files. On a fresh volume those files
contain the self-signed certificate created by setup. Clients trust the issuing CA
through their own truststore. Replication uses its own `ads-truststore`.

For a [cert-manager Certificate](https://cert-manager.io/docs/reference/api-docs/#cert-manager.io/v1.JKSKeystore),
request a JKS keystore with the required alias. This example requires cert-manager 1.15
or later and its matching CRDs. For this JKS example, use a single-line ASCII password
with no carriage return or line feed in the Secret. The pod template projects the generated
keystore and the password into the same directory. If the pod already has a projected
`SECRET_VOLUME`, add these sources to it.

```yaml
# Certificate spec
spec:
  secretName: opendj-admin-tls
  dnsNames: [opendj.example.com]
  keystores:
    jks:
      create: true
      alias: admin-cert
      passwordSecretRef: { name: opendj-admin-password, key: password }
---
# StatefulSet pod template spec
volumes:
  - name: secrets
    projected:
      sources:
        - secret:
            name: opendj-admin-tls
            items: [{ key: keystore.jks, path: admin-keystore }]
        - secret:
            name: opendj-admin-password
            items: [{ key: password, path: admin-keystore.pin }]
containers:
  - name: opendj
    volumeMounts:
      - { name: secrets, mountPath: /var/secrets/opendj, readOnly: true }
```

Keep the `admin-cert` alias and the same keystore password for routine certificate
renewals. After Kubernetes projects the renewed Secret, the next `SECRET_VOLUME_REFRESH`
check validates and installs the pair. New TLS connections use the renewed certificate
without a rollout.

To rotate the password in this two-Secret setup, update the password Secret and trigger
reissuance with [`cmctl renew`](https://cert-manager.io/docs/reference/cmctl/#renew).
The pod can see the new password before cert-manager publishes the matching JKS.
OpenDJ keeps the installed pair during that interval. Wait for cert-manager to publish
the new JKS and Kubernetes to project both files, then verify the renewed certificate.
With `SECRET_VOLUME_REFRESH=0`, roll the pods after both files are ready, then verify
the certificate.

To verify the renewal, compare the served serial number with the renewed certificate and
run a read-only administrative command. The example uses the issuing CA certificate
(`ca.pem`), a client JKS truststore (`admin-ca.jks`) containing that CA, and local
password files for the bind account and client truststore.

```bash
openssl s_client -connect opendj.example.com:4444 -servername opendj.example.com \
  -verify_hostname opendj.example.com -verify_return_error -CAfile ca.pem </dev/null |
  openssl x509 -noout -serial -dates

dsconfig get-administration-connector-prop --hostname opendj.example.com --port 4444 \
  --bindDN 'cn=Directory Manager' --bindPasswordFile root-password \
  --trustStorePath admin-ca.jks --trustStorePasswordFile truststore.pin --no-prompt
```

## Environment Variables

| Variable                | Default Value                   | Description                                                                                                                                                                                                                                             |
|-------------------------|---------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| ADD_BASE_ENTRY          |                                 | if set --addBaseEntry , creates base DN entry                                                                                                                                                                                                           |
| SAMPLE_DATA             | -                               | with ADD_BASE_ENTRY set, imports that many generated users under BASE_DN instead of the base entry alone                                                                                                                                                 |
| PORT                    | 1389                            | LDAP Listener Port                                                                                                                                                                                                                                      |
| LDAPS_PORT              | 1636                            | LDAPS Listener Port                                                                                                                                                                                                                                     |
| BASE_DN                 | dc=example,dc=com               | OpenDJ Base DN                                                                                                                                                                                                                                          |
| ROOT_USER_DN            | cn=Directory Manager            | Initial root user DN                                                                                                                                                                                                                                    |
| ROOT_PASSWORD           | password                        | Initial root user password; the bootstrap fails if it contains a line break (CR or LF)                                                                                                                                                                  |
| SECRET_VOLUME           | /var/secrets/opendj             | Mounted volume for LDAP and administration keystores, see [Certificates](#certificates) |
| SECRET_VOLUME_REFRESH   | 60                              | While the server runs, `SECRET_VOLUME` is checked again every that many seconds and changed files are copied again; `0` copies them on start only                                                                                                       |
| MASTER_SERVER           | -                               | Replication master server; with `simple` it works as a one-element `REPLICATION_PEERS`                                                                                                                                                                  |
| REPLICATION_PEERS       | value of MASTER_SERVER          | every server of the replication topology by DNS name, comma separated; the first entry may seed a new topology, and servers no longer listed are removed from it, see [Replication](#replication) |
| REPLICATION_ROLE        | combined                        | with `OPENDJ_REPLICATION_TYPE=simple`, the part this server takes: `combined`, `directory` (no replication server of its own) or `replication` (a replication server without data), see [Server roles](#server-roles) |
| REPLICATION_PORT        | 8989                            | replication port, the same on every server of the topology                                                                                                                                                                                              |
| REPLICATION_RETRY_COUNT | 30                              | rounds of join attempts through every peer before the join gives up: the first peer of `REPLICATION_PEERS` then seeds the topology, any other server stays `unhealthy`; a value that is not a whole number above 0 falls back to 30 |
| REPLICATION_RETRY_INTERVAL | 10                           | seconds between rounds of join attempts, plus a random part of as much again; a value that is not a whole number falls back to 10 |
| REPLICATION_ATTEMPT_TIMEOUT | 120                             | seconds a single `dsreplication enable` may take before it is killed and tried again; it can hang on a peer that stops mid-operation, so a value that is not a whole number above 0 falls back to 120 |
| REPLICATION_INITIALIZE_TIMEOUT | 0                               | seconds a single `dsreplication initialize` - a full import of `BASE_DN` - may take before it is killed and tried again; `0` sets no bound, and so does a value that is not a whole number |
| VERSION                 | -                               | OpenDJ version                                                                                                                                                                                                                                          |
| OPENDJ_USER             | opendj                          | user which runs OpenDJ                                                                                                                                                                                                                                  |
| OPENDJ_REPLICATION_TYPE | -                               | OpenDJ Replication type, valid values are: <ul><li>simple - standard replication, joined in the background on every start, see [Replication](#replication)</li><li>srs - standalone replication servers (one-shot, deprecated)</li><li>sdsr - Standalone Directory Server Replicas (one-shot, deprecated)</li><li>rg - Replication Groups (one-shot, deprecated)</li></ul>Other values will be ignored |
| OPENDJ_SSL_OPTIONS      | --generateSelfSignedCertificate | you can replace ssl options at here, like : "--usePkcs12keyStore /opt/domain.pfx --keyStorePassword domain"                                                                                                                                             |
| OPENDJ_JAVA_ARGS        | -server                         | extra instance java args                                                                                                                                                                                                                                |
| BACKEND_TYPE            | je                              | OpenDJ backend type, see [dsconfig create-backend](https://doc.openidentityplatform.org/opendj/reference/dsconfig-subcommands-ref#dsconfig-create-backend) documentation                                                                                |
| BACKEND_DB_DIRECTORY    | db                              | OpenDJ `db-directory` attribute for backend                                                                                                                                                                                                             |
| SETUP_ARGS              | -                               | extra setup args                                                                                                                                                                                                                                        |
| HEALTHCHECK_BIND_DN     | -                               | DN the health check binds as, for an instance that rejects unauthenticated requests; unset, the health check searches the root DSE anonymously |
| HEALTHCHECK_BIND_PASSWORD_FILE | -                               | file in the container holding the password of `HEALTHCHECK_BIND_DN` |
