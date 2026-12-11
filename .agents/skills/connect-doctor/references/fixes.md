# Fix examples

Use only the example that fits the doctor's `detail` and `nextStep`. Fill in repository ids and locations from the doctor's results, never from a guess. The developer applies each snippet locally and shares only redacted doctor output.

## Java or Maven unavailable

Follow the installation guide linked by the launcher or doctor for the JDK version named in `pom.xml`. The command-line Java and the JDK used by Maven both need to match it. When Maven is missing, use the Maven installation location the doctor names; no IDE is needed to run the doctor.

## Missing repository credentials or intercepted mirror

The developer adds a `<server>` entry to their own Maven `settings.xml`, using the repository id the doctor reports. The following example uses environment substitutions; the developer sets the variables privately, or replaces the placeholders locally:

```xml
<server>
  <id>REPOSITORY_ID_FROM_DOCTOR</id>
  <username>${env.ARTIFACTORY_USR}</username>
  <password>${env.ARTIFACTORY_PSW}</password>
</server>
```

When a mirror intercepts the SDK repository and does not serve it, the developer adds the doctor's `!REPOSITORY_ID` exclusion to that mirror's `mirrorOf` list. Keep the mirror's other exclusions intact. A 401 means credentials were rejected; a 403 means access was denied. Neither is fixed by asking the developer for a token.

## Proxy or certificate

When the doctor says Maven needs a proxy, the developer adds a `<proxy>` entry to their own `settings.xml` with the host and port appropriate for their network. A proxy configured in an IDE or environment does not automatically configure Maven. Example:

```xml
<proxy>
  <id>corporate</id>
  <active>true</active>
  <protocol>http</protocol>
  <host>PROXY_HOST</host>
  <port>PROXY_PORT</port>
  <nonProxyHosts>localhost|127.0.0.1</nonProxyHosts>
</proxy>
```

Preserve any corporate bypass hosts the developer already uses. A 407 needs proxy authentication configured privately by the developer. For an untrusted certificate behind TLS inspection, follow the installation guide and use only an organization-approved CA in the **JDK Maven runs on**. Unknown host, refused connection, and timeout require the network, proxy, or host/port action named by the doctor; do not claim one cause without its evidence.

## Example test or SDK-managed local test server

Use the doctor's reported next step. A failure to rename the server directory on Windows does not prove that `server.jar` is running; another process may hold a file open. The developer can follow the server-shutdown troubleshooting guide if the doctor names that issue. A skipped example test does not verify the full setup.
