// Connect SDK setup doctor.
//
// Run from the root of this example project with `./connect-doctor` (macOS/Linux) or
// `connect-doctor.cmd` (Windows). It checks the local JDK and Maven setup, settings.xml,
// proxy configuration and access to the GE Vernova Artifactory, then runs one example test.
//
// It makes no network calls of its own: Maven makes every network call, using the
// developer's own settings. It never extracts or prints a password. Apart from what
// `mvn test` writes for the example test, it writes only inside the system temp
// directory, and never changes project sources, settings.xml or a JDK truststore.
//
// No package declaration: this file ships and runs on its own, with
// `java ConnectDoctor.java`, which requires the class to stay in the default package.

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

public class ConnectDoctor {

    private static final String CENTRAL_URL = "https://repo.maven.apache.org/maven2/";
    private static final String SDK_ARTIFACT_ID = "flow-developer-sdk";
    private static final String DEPENDENCY_PLUGIN_GAV = "org.apache.maven.plugins:maven-dependency-plugin:3.9.0";

    public static void main(String[] args) throws Exception {
        boolean json = List.of(args).contains("--json");
        boolean skipSmokeTest = List.of(args).contains("--skip-smoke-test");

        // Lets the JDK read the OS proxy configuration (Windows, macOS, GNOME) through
        // ProxySelector, for the proxy report below.
        System.setProperty("java.net.useSystemProxies", "true");

        Path projectRoot = Paths.get(System.getProperty("user.dir"));
        Path pomFile = projectRoot.resolve("pom.xml");
        if (!Files.isRegularFile(pomFile)) {
            CheckResult onlyResult = CheckResult.fail(
                    "project",
                    "Find the project",
                    "No pom.xml found in " + projectRoot,
                    "Run connect-doctor from the root of the example project, where pom.xml lives.");
            report(List.of(onlyResult), json);
            System.exit(1);
            return;
        }

        List<CheckResult> results = new ArrayList<>();
        ProjectFacts facts;
        try {
            facts = ProjectFacts.readFrom(pomFile);
        } catch (Exception e) {
            results.add(CheckResult.fail("project", "Read the project", "Could not read the example project's pom.xml.",
                    "Make sure pom.xml is the example project's own file, unmodified."));
            report(results, json);
            System.exit(1);
            return;
        }

        CheckResult commandLineJdk = checkCommandLineJdk(facts);
        results.add(commandLineJdk);

        MavenProbe mavenProbe = probeMaven();
        CheckResult mavenCheck = checkMaven(facts, mavenProbe);
        results.add(mavenCheck);

        SettingsFiles settingsFiles = mavenSettingsFiles(mavenProbe, projectRoot);
        MavenSettings settings = MavenSettings.EMPTY;
        CheckResult settingsIssue = null;
        if (!settingsFiles.discovered()) {
            settingsIssue = CheckResult.warn("settings-repository", "Repository configuration",
                    "Could not determine which settings.xml files Maven reads.",
                    "Check Maven's startup errors and settings file configuration, then rerun connect-doctor.");
        } else {
            try {
                settings = MavenSettings.read(settingsFiles.user(), settingsFiles.global());
            } catch (IOException e) {
                settingsIssue = CheckResult.fail("settings-repository", "Repository configuration",
                        "Could not parse Maven settings.xml.",
                        "Fix the malformed or unreadable settings.xml file and rerun connect-doctor.");
            }
        }
        if (settingsIssue != null) {
            results.add(settingsIssue);
            results.add(CheckResult.warn("proxy-report", "Proxy configuration",
                    "Cannot inspect Maven proxies because settings.xml could not be read reliably.",
                    settingsIssue.nextStep()));
            results.add(CheckResult.warn("proxy-mismatch", "Proxy mismatch",
                    "Cannot compare proxy routes without Maven's settings.", settingsIssue.nextStep()));
        } else {
            results.add(checkRepositoryConfig(facts, settings, settingsFiles.user()));
            List<ProxyFact> proxyFacts = detectProxies(facts, settings);
            results.add(checkProxyReport(proxyFacts));
            results.add(checkProxyMismatch(proxyFacts));
        }

        CheckResult accessCheck;
        if (mavenProbe.found()) {
            accessCheck = checkArtifactoryAccess(facts, interceptingMirror(facts, settings), settingsIssue == null,
                    projectRoot, ConnectDoctor::runAccessCheckProcess);
        } else {
            accessCheck = CheckResult.skipped("artifactory-access", "Access to Artifactory",
                    "Skipped: Maven was not found.");
        }
        results.add(accessCheck);

        results.add(smokeTestResult(skipSmokeTest, mavenProbe, projectRoot));

        if (settingsFiles.discovered()) {
            results.add(intellijHint(facts, mavenProbe, settingsFiles.user()));
        } else {
            results.add(CheckResult.warn("intellij-hint", "Compare with IntelliJ",
                    "The Maven settings file could not be identified.",
                    "Compare IntelliJ's Maven settings with the file Maven reports after its startup errors are fixed."));
        }

        report(results, json);

        System.exit(exitCode(results));
    }

    static int exitCode(List<CheckResult> results) {
        return results.stream().anyMatch(r -> r.status() == Status.FAIL || r.status() == Status.SKIPPED) ? 1 : 0;
    }

    // ---------------------------------------------------------------------
    // Check 1: the command-line JDK
    // ---------------------------------------------------------------------

    static CheckResult checkCommandLineJdk(ProjectFacts facts) {
        String version = System.getProperty("java.version");
        String home = System.getProperty("java.home");
        int major = majorVersion(version);
        if (facts.requiredJdkMajor().isPresent() && major != facts.requiredJdkMajor().get()) {
            return CheckResult.fail("jdk-cli", "Command-line JDK",
                    "java -version reports " + version + " (" + home + "), but this SDK needs JDK "
                            + facts.requiredJdkMajor().get() + ".",
                    "Install JDK " + facts.requiredJdkMajor().get()
                            + " and make it the default `java` on your PATH, then rerun connect-doctor.");
        }
        return CheckResult.ok("jdk-cli", "Command-line JDK", "java " + version + " (" + home + ").");
    }

    // ---------------------------------------------------------------------
    // Check 2: Maven and the JDK it runs on
    // ---------------------------------------------------------------------

    record MavenProbe(boolean found, String version, String javaVersion, String javaHome, Path mavenHome,
            String rawOutput) {
    }

    static List<String> mavenCommand(String... args) {
        List<String> command = new ArrayList<>();
        if (isWindows()) {
            // ProcessBuilder does not apply Windows' PATHEXT search to a bare "mvn", which
            // is really the mvn.cmd script. Routing through cmd.exe resolves it the same
            // way a developer's own shell would.
            command.add("cmd.exe");
            command.add("/c");
        }
        command.add("mvn");
        command.addAll(List.of(args));
        return command;
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    static MavenProbe probeMaven() {
        ProcessResult result;
        try {
            result = runProcess(mavenCommand("-v"), null, Duration.ofSeconds(30));
        } catch (IOException e) {
            return new MavenProbe(false, null, null, null, null, e.getMessage());
        }
        if (result.timedOut() || result.exitCode() != 0) {
            return new MavenProbe(false, null, null, null, null, result.output());
        }
        String output = result.output();
        String version = firstMatch(output, "Apache Maven ([0-9][^ \\n]*)");
        String javaVersion = firstMatch(output, "Java version:\\s*([^,\\n]+)");
        String javaHome = firstMatch(output, "runtime:\\s*([^\\n]+)");
        String mavenHome = firstMatch(output, "Maven home:\\s*([^\\n]+)");
        Path mavenHomePath = mavenHome == null ? null : Paths.get(mavenHome.trim());
        return new MavenProbe(true, version, javaVersion, javaHome, mavenHomePath, output);
    }

    record SettingsFiles(Path user, Path global, boolean discovered) {
    }

    /**
     * The settings files Maven itself reads, which differ from the defaults when -s or -gs
     * comes from MAVEN_ARGS (as in Connect's CI) or the project's .mvn/maven.config. A
     * goal-less debug run names them and then stops, without touching the network.
     */
    static SettingsFiles mavenSettingsFiles(MavenProbe probe, Path projectRoot) {
        Path defaultUser = Paths.get(System.getProperty("user.home"), ".m2", "settings.xml");
        Path defaultGlobal = probe.mavenHome() == null ? null : probe.mavenHome().resolve("conf").resolve("settings.xml");
        if (!probe.found()) {
            return new SettingsFiles(defaultUser, defaultGlobal, false);
        }
        try {
            ProcessResult result = runAccessCheckProcess(mavenCommand("-X"), projectRoot, Duration.ofSeconds(30));
            return result.timedOut()
                    ? new SettingsFiles(defaultUser, defaultGlobal, false)
                    : settingsFilesFrom(result.output(), defaultUser, defaultGlobal);
        } catch (IOException e) {
            return new SettingsFiles(defaultUser, defaultGlobal, false);
        }
    }

    static SettingsFiles settingsFilesFrom(String debugOutput, Path defaultUser, Path defaultGlobal) {
        String user = firstMatch(debugOutput, "Reading user settings from ([^\\r\\n]+)");
        String global = firstMatch(debugOutput, "Reading global settings from ([^\\r\\n]+)");
        return new SettingsFiles(
                user == null ? defaultUser : Paths.get(user),
                global == null ? defaultGlobal : Paths.get(global),
                user != null && global != null);
    }

    static CheckResult checkMaven(ProjectFacts facts, MavenProbe probe) {
        if (!probe.found()) {
            return CheckResult.fail("maven", "Maven",
                    "Could not run `mvn -v`.",
                    "Install Maven, or find the Maven bundled with IntelliJ under its installation's "
                            + "plugins/maven/lib/maven3 directory, and add it to your PATH.");
        }
        int major = majorVersion(probe.javaVersion());
        String detail = "Maven " + probe.version() + ", running on Java " + probe.javaVersion()
                + " (" + probe.javaHome() + ").";
        if (facts.requiredJdkMajor().isPresent() && major != facts.requiredJdkMajor().get()) {
            return CheckResult.fail("maven", "Maven", detail,
                    "Maven is running on the wrong JDK for this SDK. Point JAVA_HOME at JDK "
                            + facts.requiredJdkMajor().get() + ", or at the JDK IntelliJ shows under "
                            + "File > Project Structure > SDK, then rerun connect-doctor.");
        }
        return CheckResult.ok("maven", "Maven", detail);
    }

    // ---------------------------------------------------------------------
    // Project facts, read from this project's own pom.xml
    // ---------------------------------------------------------------------

    record ProjectFacts(Optional<Integer> requiredJdkMajor, String sdkGroupId, String sdkArtifactId,
            String sdkVersion, String repositoryId, String repositoryUrl) {

        static ProjectFacts readFrom(Path pomFile) throws Exception {
            Document doc = parseXml(pomFile);
            Element root = doc.getDocumentElement();
            Optional<Element> properties = directChild(root, "properties");

            Optional<Integer> jdkMajor = properties
                    .flatMap(p -> childText(p, "jdk-version"))
                    .map(v -> resolveProperties(v, properties))
                    .map(ConnectDoctor::majorVersion)
                    .filter(v -> v > 0)
                    .map(Optional::of)
                    .orElse(Optional.empty());

            Element dependency = directChild(root, "dependencies")
                    .map(deps -> directChildren(deps, "dependency"))
                    .orElseGet(List::of)
                    .stream()
                    .filter(dep -> childText(dep, "artifactId").map(SDK_ARTIFACT_ID::equals).orElse(false))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "No " + SDK_ARTIFACT_ID + " dependency found in pom.xml"));

            Element repository = directChild(root, "repositories")
                    .map(repos -> directChildren(repos, "repository"))
                    .orElseGet(List::of)
                    .stream()
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("No <repository> found in pom.xml"));

            String repositoryUrl = resolveProperties(childText(repository, "url").orElseThrow(), properties);
            URI repositoryUri = URI.create(repositoryUrl);
            if (repositoryUri.getScheme() == null
                    || (("http".equalsIgnoreCase(repositoryUri.getScheme())
                            || "https".equalsIgnoreCase(repositoryUri.getScheme()))
                            && repositoryUri.getHost() == null)) {
                throw new IllegalStateException("Invalid repository URL in pom.xml");
            }

            return new ProjectFacts(
                    jdkMajor,
                    resolveProperties(childText(dependency, "groupId").orElseThrow(), properties),
                    resolveProperties(childText(dependency, "artifactId").orElseThrow(), properties),
                    resolveProperties(childText(dependency, "version").orElseThrow(), properties),
                    resolveProperties(childText(repository, "id").orElseThrow(), properties),
                    repositoryUrl);
        }

        private static final Pattern PROPERTY_REFERENCE = Pattern.compile("\\$\\{([^{}]+)}");

        /**
         * Replaces each {@code ${name}} with the pom's own {@code <properties>} value, as the
         * example project writes its SDK version: {@code <version>${flow-developer-sdk-version}</version>}.
         * A reference the pom does not define fails, rather than sending Maven an invalid version.
         */
        static String resolveProperties(String value, Optional<Element> properties) {
            return resolveProperties(value, properties, new HashSet<>());
        }

        private static String resolveProperties(String value, Optional<Element> properties, Set<String> resolving) {
            Matcher references = PROPERTY_REFERENCE.matcher(value);
            StringBuilder resolved = new StringBuilder();
            while (references.find()) {
                String name = references.group(1);
                if (!resolving.add(name)) {
                    throw new IllegalStateException("Circular pom.xml property: " + name);
                }
                String replacement;
                try {
                    replacement = properties.flatMap(p -> childText(p, name))
                            .orElseThrow(() -> new IllegalStateException(
                                    "pom.xml refers to ${" + name + "}, but its <properties> do not set it"));
                    replacement = resolveProperties(replacement, properties, resolving);
                } finally {
                    resolving.remove(name);
                }
                references.appendReplacement(resolved, Matcher.quoteReplacement(replacement));
            }
            references.appendTail(resolved);
            if (resolved.indexOf("${") >= 0) {
                throw new IllegalStateException("Unresolved pom.xml property: " + resolved);
            }
            return resolved.toString();
        }
    }

    // ---------------------------------------------------------------------
    // Check 3: settings.xml has the right server, and no mirror intercepts it
    // ---------------------------------------------------------------------

    record Server(String id) {
    }

    record Mirror(String id, String mirrorOf, String url) {
    }

    record ActiveProxy(String id, String protocol, String host, int port, String nonProxyHosts, boolean active,
            boolean unresolved) {
        ActiveProxy(String id, String protocol, String host, int port, String nonProxyHosts) {
            this(id, protocol, host, port, nonProxyHosts, true, false);
        }
    }

    record MavenSettings(List<Server> servers, List<Mirror> mirrors, List<ActiveProxy> proxies) {

        static final MavenSettings EMPTY = new MavenSettings(List.of(), List.of(), List.of());

        static MavenSettings read(Path userSettingsFile, Path globalSettingsFile) throws IOException {
            MavenSettings user = readOne(userSettingsFile);
            MavenSettings global = globalSettingsFile == null ? EMPTY : readOne(globalSettingsFile);
            List<Server> servers = concat(user.servers(), global.servers());
            List<Mirror> mirrors = mergeById(user.mirrors(), global.mirrors(), Mirror::id);
            List<ActiveProxy> proxies = mergeById(user.proxies(), global.proxies(), ActiveProxy::id).stream()
                    .filter(ActiveProxy::active).toList();
            return new MavenSettings(servers, mirrors, proxies);
        }

        private static <T> List<T> mergeById(List<T> user, List<T> global, Function<T, String> id) {
            List<T> result = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (T entry : concat(user, global)) {
                if (seen.add(id.apply(entry))) {
                    result.add(entry);
                }
            }
            return result;
        }

        private static <T> List<T> concat(List<T> a, List<T> b) {
            List<T> result = new ArrayList<>(a);
            result.addAll(b);
            return result;
        }

        static MavenSettings readOne(Path file) throws IOException {
            if (Files.notExists(file)) {
                return EMPTY;
            }
            if (!Files.isRegularFile(file)) {
                throw new IOException("Could not parse settings.xml.");
            }
            try {
                Document doc = parseXml(file);
                Element root = doc.getDocumentElement();

                List<Server> servers = directChild(root, "servers")
                        .map(el -> directChildren(el, "server"))
                        .orElseGet(List::of)
                        .stream()
                        .flatMap(el -> childText(el, "id").stream())
                        .map(Server::new)
                        .collect(Collectors.toList());

                List<Mirror> mirrors = directChild(root, "mirrors")
                        .map(el -> directChildren(el, "mirror"))
                        .orElseGet(List::of)
                        .stream()
                        .map(el -> new Mirror(
                                childText(el, "id").orElse(""),
                                childText(el, "mirrorOf").orElse(""),
                                childText(el, "url").orElse("")))
                        .collect(Collectors.toList());

                List<ActiveProxy> proxies = directChild(root, "proxies")
                        .map(el -> directChildren(el, "proxy"))
                        .orElseGet(List::of)
                        .stream()
                        .map(el -> {
                            String host = childText(el, "host").orElse("");
                            Optional<String> portText = childText(el, "port");
                            String nonProxyHosts = childText(el, "nonProxyHosts").orElse("");
                            int port = portText.map(ConnectDoctor::parsePort).orElse(8080);
                            boolean unresolved = host.isBlank() || host.contains("${")
                                    || portText.orElse("").contains("${")
                                    || nonProxyHosts.contains("${")
                                    || (portText.isPresent() && (port < 1 || port > 65535));
                            return new ActiveProxy(
                                    childText(el, "id").orElse(""),
                                    childText(el, "protocol").orElse("http"),
                                    host, port, nonProxyHosts,
                                    childText(el, "active").map(a -> !"false".equalsIgnoreCase(a)).orElse(true),
                                    unresolved);
                        })
                        .collect(Collectors.toList());

                return new MavenSettings(servers, mirrors, proxies);
            } catch (ParserConfigurationException | SAXException | IOException e) {
                throw new IOException("Could not parse settings.xml.", e);
            }
        }
    }

    /**
     * Approximates Maven's {@code mirrorOf} matching: a comma-separated list of repository
     * ids, where {@code *} matches every repository, {@code external:*} is treated the same
     * as {@code *} here, and a matching {@code !} excludes an id regardless of token order.
     */
    static boolean mirrorIntercepts(Mirror mirror, String repositoryId) {
        boolean matches = false;
        for (String token : mirror.mirrorOf().split(",")) {
            String t = token.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (t.startsWith("!")) {
                if (t.substring(1).equals(repositoryId)) {
                    return false;
                }
            } else if (t.equals("*") || t.equals("external:*") || t.equals(repositoryId)) {
                matches = true;
            }
        }
        return matches;
    }

    static Optional<Mirror> interceptingMirror(ProjectFacts facts, MavenSettings settings) {
        Optional<Mirror> exact = settings.mirrors().stream()
                .filter(m -> m.mirrorOf().equals(facts.repositoryId()))
                .findFirst();
        return exact.isPresent() ? exact : settings.mirrors().stream()
                .filter(m -> mirrorIntercepts(m, facts.repositoryId()))
                .findFirst();
    }

    static CheckResult checkRepositoryConfig(ProjectFacts facts, MavenSettings settings) {
        return checkRepositoryConfig(facts, settings, Paths.get(System.getProperty("user.home"), ".m2", "settings.xml"));
    }

    static CheckResult checkRepositoryConfig(ProjectFacts facts, MavenSettings settings, Path userSettingsFile) {
        boolean serverFound = settings.servers().stream().anyMatch(s -> s.id().equals(facts.repositoryId()));
        boolean unresolvedServerId = settings.servers().stream().anyMatch(s -> s.id().contains("${"));
        Optional<Mirror> intercepting = interceptingMirror(facts, settings);

        // A warning, not a failure: an organisation's own mirror can serve the SDK, as GE
        // Vernova's internal virtual-mvn does, while a customer's corporate mirror usually
        // cannot. Only the access check can tell the two apart.
        if (intercepting.isPresent()) {
            Mirror m = intercepting.get();
            boolean mirrorServerFound = settings.servers().stream().anyMatch(s -> s.id().equals(m.id()));
            return CheckResult.warn("settings-repository", "Repository configuration",
                    "Mirror '" + m.id() + "' (mirrorOf=\"" + m.mirrorOf() + "\""
                            + ") intercepts repository '" + facts.repositoryId() + "', so Maven fetches the SDK "
                            + "from that mirror, "
                            + (mirrorServerFound
                                    ? "with the credentials of <server> '" + m.id() + "'."
                                    : unresolvedServerId
                                            ? "but its credentials cannot be confirmed because a <server> id "
                                                    + "contains an unresolved property."
                                            : "without credentials, since settings.xml has no <server> '" + m.id()
                                                    + "'.")
                            + " That works only if the mirror serves the SDK: the access check shows whether it does.",
                    "If the access check fails, exclude '" + facts.repositoryId() + "' from that mirror, for example "
                            + "mirrorOf=\"*,!" + facts.repositoryId() + "\", and add a <server> with id '"
                            + facts.repositoryId() + "'.");
        }
        if (!serverFound) {
            if (unresolvedServerId) {
                return CheckResult.warn("settings-repository", "Repository configuration",
                        "A <server> id in settings.xml contains an unresolved property, so the credentials for '"
                                + facts.repositoryId() + "' cannot be confirmed.",
                        "Check the resolved <server> ids and the Maven access check before changing settings.xml.");
            }
            return CheckResult.fail("settings-repository", "Repository configuration",
                    "No <server> with id '" + facts.repositoryId() + "' in settings.xml.",
                    "Add a <server> with id '" + facts.repositoryId()
                            + "' and your Artifactory credentials to " + userSettingsFile + ".");
        }
        return CheckResult.ok("settings-repository", "Repository configuration",
                "settings.xml has a server for '" + facts.repositoryId() + "', and no mirror intercepts it.");
    }

    // ---------------------------------------------------------------------
    // Checks 4 and 5: proxy configuration (r13, r14)
    // ---------------------------------------------------------------------

    enum ProxySource { OS, ENVIRONMENT, MAVEN }

    enum ProxyRoute { PROXIED, DIRECT, INVALID, UNRESOLVED }

    record ProxyFact(ProxySource type, String source, String target, String host, int port, ProxyRoute route) {
        ProxyFact(ProxySource type, String source, String target, String host, int port) {
            this(type, source, target, host, port, host == null ? ProxyRoute.DIRECT : ProxyRoute.PROXIED);
        }
    }

    static List<ProxyFact> detectProxies(ProjectFacts facts, MavenSettings settings) {
        List<ProxyFact> result = new ArrayList<>();
        Map<String, URI> targets = Map.of(
                "Artifactory", URI.create(facts.repositoryUrl()),
                "Central", URI.create(CENTRAL_URL));

        targets.forEach((label, target) -> {
            for (Proxy p : ProxySelector.getDefault().select(target)) {
                if (p.type() != Proxy.Type.DIRECT && p.address() instanceof InetSocketAddress addr) {
                    result.add(new ProxyFact(ProxySource.OS, "OS", label, addr.getHostString(), addr.getPort()));
                }
            }
        });

        result.addAll(environmentProxies(targets, System.getenv()));

        for (ActiveProxy proxy : settings.proxies()) {
            if (!proxy.active() || (!"https".equalsIgnoreCase(proxy.protocol())
                    && !"http".equalsIgnoreCase(proxy.protocol()))) {
                continue;
            }
            targets.forEach((label, target) -> {
                if (proxy.unresolved()) {
                    result.add(new ProxyFact(ProxySource.MAVEN, "Maven settings.xml (" + proxy.id() + ")",
                            label, null, 0, ProxyRoute.UNRESOLVED));
                } else if (!matchesNonProxyHosts(proxy.nonProxyHosts(), target.getHost())) {
                    result.add(new ProxyFact(ProxySource.MAVEN, "Maven settings.xml (" + proxy.id() + ")",
                            label, proxy.host(), proxy.port()));
                }
            });
        }

        return result;
    }

    static List<ProxyFact> environmentProxies(Map<String, URI> targets, Map<String, String> environment) {
        String value = environment.get("HTTPS_PROXY");
        if (value == null || value.isBlank()) {
            value = environment.get("https_proxy");
        }
        if (value == null || value.isBlank()) {
            return List.of();
        }
        URI proxy;
        try {
            proxy = envProxyUrl(value);
        } catch (IllegalArgumentException e) {
            proxy = null;
        }
        String noProxy = environment.get("NO_PROXY");
        String bypass = noProxy == null || noProxy.isBlank() ? environment.getOrDefault("no_proxy", "") : noProxy;
        URI parsedProxy = proxy;
        return targets.entrySet().stream()
                .map(entry -> matchesNoProxy(bypass, entry.getValue())
                        ? new ProxyFact(ProxySource.ENVIRONMENT, "environment", entry.getKey(), null, 0)
                        : parsedProxy == null
                                ? new ProxyFact(ProxySource.ENVIRONMENT, "environment", entry.getKey(), null, 0,
                                        ProxyRoute.INVALID)
                                : new ProxyFact(ProxySource.ENVIRONMENT, "environment", entry.getKey(),
                                        parsedProxy.getHost(), resolvePort(parsedProxy)))
                .toList();
    }

    static boolean matchesNoProxy(String noProxy, URI target) {
        if (noProxy == null || target.getHost() == null) {
            return false;
        }
        String host = target.getHost().toLowerCase(Locale.ROOT);
        int port = target.getPort() == -1 ? ("https".equalsIgnoreCase(target.getScheme()) ? 443 : 80)
                : target.getPort();
        for (String token : noProxy.split(",")) {
            String pattern = token.trim().toLowerCase(Locale.ROOT);
            int colon = pattern.lastIndexOf(':');
            if (colon >= 0 && colon == pattern.indexOf(':') && pattern.substring(colon + 1).matches("[0-9]+")) {
                if (!pattern.substring(colon + 1).equals(String.valueOf(port))) {
                    continue;
                }
                pattern = pattern.substring(0, colon);
            }
            if (pattern.equals("*")) {
                return true;
            }
            if (pattern.startsWith("*.")) {
                pattern = pattern.substring(1);
            }
            if (pattern.startsWith(".")) {
                if (host.equals(pattern.substring(1)) || host.endsWith(pattern)) {
                    return true;
                }
            } else if (!pattern.isEmpty() && (host.equals(pattern) || host.endsWith("." + pattern))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Maven's {@code nonProxyHosts} is a {@code |}-separated list of hosts to reach
     * directly, each allowing a single leading or trailing {@code *} wildcard.
     */
    static boolean matchesNonProxyHosts(String nonProxyHosts, String host) {
        if (nonProxyHosts == null || nonProxyHosts.isBlank() || host == null) {
            return false;
        }
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        for (String pattern : nonProxyHosts.split("\\|")) {
            String p = pattern.trim().toLowerCase(Locale.ROOT);
            if (p.isEmpty()) {
                continue;
            }
            if (p.startsWith("*") && normalizedHost.endsWith(p.substring(1))) {
                return true;
            }
            if (p.endsWith("*") && normalizedHost.startsWith(p.substring(0, p.length() - 1))) {
                return true;
            }
            if (p.equals(normalizedHost)) {
                return true;
            }
        }
        return false;
    }

    private static URI envProxyUrl(String value) {
        String address = value.trim();
        URI uri = URI.create(address.contains("://") ? address : "http://" + address);
        if (uri.getHost() == null || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Invalid environment proxy address");
        }
        return uri;
    }

    static int resolvePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    static CheckResult checkProxyReport(List<ProxyFact> proxies) {
        if (proxies.isEmpty()) {
            return CheckResult.ok("proxy-report", "Proxy configuration",
                    "No proxy is configured for the OS, the environment or Maven.");
        }
        String detail = proxies.stream()
                .map(p -> p.source() + " (" + p.target() + "): "
                        + (p.route() == ProxyRoute.INVALID ? "invalid proxy address"
                                : p.route() == ProxyRoute.UNRESOLVED ? "unresolved settings property"
                                : p.route() == ProxyRoute.DIRECT ? "direct (NO_PROXY)" : p.host() + ":" + p.port()))
                .collect(Collectors.joining("; "));
        if (proxies.stream().anyMatch(p -> p.route() == ProxyRoute.INVALID)) {
            return CheckResult.fail("proxy-report", "Proxy configuration", detail,
                    "Set HTTPS_PROXY (or https_proxy) to a valid proxy host:port, optionally prefixed with "
                            + "http:// or https://, or unset it if no proxy is required.");
        }
        if (proxies.stream().anyMatch(p -> p.route() == ProxyRoute.UNRESOLVED)) {
            return CheckResult.warn("proxy-report", "Proxy configuration", detail,
                    "The Maven proxy host, port or nonProxyHosts could not be determined from settings.xml. "
                            + "Check Maven's effective settings and rerun connect-doctor.");
        }
        return CheckResult.ok("proxy-report", "Proxy configuration", detail);
    }

    static CheckResult checkProxyMismatch(List<ProxyFact> proxies) {
        if (proxies.stream().anyMatch(p -> p.route() == ProxyRoute.INVALID)) {
            return CheckResult.skipped("proxy-mismatch", "Proxy mismatch",
                    "Skipped: the environment proxy address is invalid. Fix it and rerun.");
        }
        if (proxies.stream().anyMatch(p -> p.route() == ProxyRoute.UNRESOLVED)) {
            return CheckResult.warn("proxy-mismatch", "Proxy mismatch",
                    "The effective Maven proxy route cannot be determined from settings.xml.",
                    "Compare the proxy routes in Maven's effective settings with your OS and environment proxies.");
        }
        String missing = proxies.stream()
                .filter(p -> p.type() != ProxySource.MAVEN && p.route() == ProxyRoute.PROXIED)
                .map(ProxyFact::target)
                .distinct()
                .filter(target -> proxies.stream()
                        .noneMatch(p -> p.type() == ProxySource.MAVEN && p.route() == ProxyRoute.PROXIED
                                && p.target().equals(target)))
                .collect(Collectors.joining(", "));
        if (!missing.isEmpty()) {
            return CheckResult.warn("proxy-mismatch", "Proxy mismatch",
                    "The OS or environment uses a proxy for " + missing
                            + ", but Maven has no active proxy for that destination and will connect directly.",
                    "Configure a Maven <proxy> for those destinations if direct access fails. "
                            + "See the proxy configuration section of the installation guide.");
        }
        return CheckResult.ok("proxy-mismatch", "Proxy mismatch",
                "Maven has an active proxy for each destination that the OS or environment proxies, "
                        + "or none is required.");
    }

    // ---------------------------------------------------------------------
    // Check 6: access to Artifactory (r4, r5)
    // ---------------------------------------------------------------------

    private static final Duration ACCESS_CHECK_TIMEOUT = Duration.ofMinutes(5);

    @FunctionalInterface
    interface ProcessRunner {
        ProcessResult run(List<String> command, Path workingDir, Duration timeout) throws IOException;
    }

    static CheckResult checkArtifactoryAccess(ProjectFacts facts, Optional<Mirror> interceptingMirror) {
        return checkArtifactoryAccess(facts, interceptingMirror, Paths.get(System.getProperty("user.dir")),
                ConnectDoctor::runAccessCheckProcess);
    }

    static CheckResult checkArtifactoryAccess(
            ProjectFacts facts, Optional<Mirror> interceptingMirror, ProcessRunner runner) {
        return checkArtifactoryAccess(facts, interceptingMirror, Paths.get(System.getProperty("user.dir")), runner);
    }

    static CheckResult checkArtifactoryAccess(
            ProjectFacts facts, Optional<Mirror> interceptingMirror, Path projectRoot, ProcessRunner runner) {
        return checkArtifactoryAccess(facts, interceptingMirror, true, projectRoot, runner);
    }

    static CheckResult checkArtifactoryAccess(
            ProjectFacts facts, Optional<Mirror> interceptingMirror, boolean settingsKnown, Path projectRoot,
            ProcessRunner runner) {
        ProcessResult result;
        try (TemporaryDirectory work = TemporaryDirectory.create("connect-doctor-work-");
                TemporaryDirectory repository = TemporaryDirectory.create("connect-doctor-m2-")) {
            Files.writeString(work.path().resolve("pom.xml"), accessCheckPom(facts));
            try {
                result = runner.run(accessCheckCommand(repository.path(), work.path().resolve("pom.xml")),
                        projectRoot, ACCESS_CHECK_TIMEOUT);
            } catch (IOException e) {
                return CheckResult.fail("artifactory-access", "Access to Artifactory",
                        "Could not run Maven for the access check.",
                        "Check that `mvn` is on your PATH and run it yourself for more detail.");
            }
        } catch (IOException e) {
            return CheckResult.fail("artifactory-access", "Access to Artifactory",
                    "Could not create or clean up the access-check temporary directories.",
                    "Check that the system temporary directory is writable.");
        }

        String mirrorHint = settingsKnown ? mirrorHint(facts, interceptingMirror) : "";
        if (result.timedOut()) {
            return CheckResult.fail("artifactory-access", "Access to Artifactory",
                    "Maven did not respond within " + ACCESS_CHECK_TIMEOUT.toMinutes()
                            + " minutes while resolving the SDK.",
                    "This often means a proxy is required but not configured. "
                            + "See the proxy configuration section of the installation guide." + mirrorHint);
        }
        if (result.exitCode() == 0) {
            return CheckResult.ok("artifactory-access", "Access to Artifactory",
                    "Resolved " + facts.sdkArtifactId() + ":" + facts.sdkVersion() + " from "
                            + (settingsKnown
                                    ? interceptingMirror.map(m -> "mirror '" + m.id() + "'")
                                            .orElse("'" + facts.repositoryId() + "'")
                                    : "Maven's configured repositories")
                            + ".");
        }

        String expectedHost = settingsKnown
                ? interceptingMirror.map(m -> hostOf(m.url())).orElseGet(() -> hostOf(facts.repositoryUrl()))
                : null;
        FailureClassification failure = classifyMavenFailure(result.output(), expectedHost);
        return CheckResult.fail("artifactory-access", "Access to Artifactory", failure.detail(),
                failure.nextStep() + mirrorHint);
    }

    /**
     * A throwaway project that depends on the SDK's pom alone. Maven resolves a project's
     * dependencies the way every build does, applying mirrors, proxies and credentials.
     * {@code dependency:get} does not: it applies a settings.xml proxy only when the proxy's
     * protocol matches the repository's, so the common {@code <protocol>http</protocol>} proxy
     * is skipped for an https Artifactory, and the check fails where real builds succeed.
     * The wildcard exclusion keeps the check to the SDK's pom, without its dependencies.
     */
    static String accessCheckPom(ProjectFacts facts) {
        return "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n"
                + "  <modelVersion>4.0.0</modelVersion>\n"
                + "  <groupId>connect.doctor</groupId>\n"
                + "  <artifactId>access-check</artifactId>\n"
                + "  <version>1</version>\n"
                + "  <packaging>pom</packaging>\n"
                + "  <repositories>\n"
                + "    <repository>\n"
                + "      <id>" + xmlEscape(facts.repositoryId()) + "</id>\n"
                + "      <url>" + xmlEscape(facts.repositoryUrl()) + "</url>\n"
                + "    </repository>\n"
                + "  </repositories>\n"
                + "  <dependencies>\n"
                + "    <dependency>\n"
                + "      <groupId>" + xmlEscape(facts.sdkGroupId()) + "</groupId>\n"
                + "      <artifactId>" + xmlEscape(facts.sdkArtifactId()) + "</artifactId>\n"
                + "      <version>" + xmlEscape(facts.sdkVersion()) + "</version>\n"
                + "      <type>pom</type>\n"
                + "      <exclusions>\n"
                + "        <exclusion>\n"
                + "          <groupId>*</groupId>\n"
                + "          <artifactId>*</artifactId>\n"
                + "        </exclusion>\n"
                + "      </exclusions>\n"
                + "    </dependency>\n"
                + "  </dependencies>\n"
                + "</project>\n";
    }

    static List<String> accessCheckCommand(Path doctorRepo, Path pom) {
        return mavenCommand("-q", "-U", "-f", pom.toAbsolutePath().toString(),
                "-Dmaven.repo.local=" + doctorRepo, DEPENDENCY_PLUGIN_GAV + ":resolve");
    }

    private static String mirrorHint(ProjectFacts facts, Optional<Mirror> interceptingMirror) {
        return interceptingMirror.map(m -> " Requests for '" + facts.repositoryId() + "' go through mirror '"
                + m.id() + "': if that mirror does not serve the SDK, exclude '"
                + facts.repositoryId() + "' from it, for example mirrorOf=\"*,!" + facts.repositoryId() + "\".")
                .orElse("");
    }

    static String xmlEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    record TemporaryDirectory(Path path) implements AutoCloseable {
        static TemporaryDirectory create(String prefix) throws IOException {
            return new TemporaryDirectory(Files.createTempDirectory(prefix));
        }

        @Override
        public void close() throws IOException {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    // ---------------------------------------------------------------------
    // Failure classification, shared by the access check and the smoke test
    // ---------------------------------------------------------------------

    enum FailureType {
        LOCAL_TEST_SERVER, UNAUTHORIZED, FORBIDDEN, PROXY_AUTH_REQUIRED, UNTRUSTED_CERTIFICATE, UNKNOWN_HOST,
        NO_ROUTE, CONNECTION_REFUSED, TIMEOUT, PORT_IN_USE, UNKNOWN
    }

    record FailureClassification(FailureType type, String detail, String nextStep) {
    }

    // Status codes match only in the shapes Maven prints them ("status code: 401",
    // "(401)", "401 Unauthorized"), since test output is full of numbers such as
    // "Time elapsed: 1.401 s".
    private static final List<Object[]> FAILURE_PATTERNS = List.of(
            // The SDK's test log lookup failing means its long-running local test server can
            // no longer serve its log index, which then fails every flow test.
            new Object[] { Pattern.compile("(?s)(?=.*FlowServerTestLogIndex)(?=.*HTTP 500\\b)"),
                    FailureType.LOCAL_TEST_SERVER },
            new Object[] { Pattern.compile("(?i)status code: 401|\\(401\\)|401 unauthorized"),
                    FailureType.UNAUTHORIZED },
            new Object[] { Pattern.compile("(?i)status code: 403|\\(403\\)|403 forbidden"),
                    FailureType.FORBIDDEN },
            new Object[] { Pattern.compile("(?i)status code: 407|\\(407\\)|proxy authentication required"),
                    FailureType.PROXY_AUTH_REQUIRED },
            new Object[] { Pattern.compile("(?i)PKIX path building failed|unable to find valid certification path"
                    + "|SSLHandshakeException"), FailureType.UNTRUSTED_CERTIFICATE },
            new Object[] { Pattern.compile("(?i)UnknownHostException|name or service not known"
                    + "|nodename nor servname provided"), FailureType.UNKNOWN_HOST },
            new Object[] { Pattern.compile("(?i)no route to host|NoRouteToHostException|network is unreachable"),
                    FailureType.NO_ROUTE },
            new Object[] { Pattern.compile("(?i)connection refused"), FailureType.CONNECTION_REFUSED },
            new Object[] { Pattern.compile("(?i)connect timed out|read timed out|ConnectTimeoutException"),
                    FailureType.TIMEOUT },
            new Object[] { Pattern.compile("(?i)address already in use|BindException"), FailureType.PORT_IN_USE });

    static FailureClassification classifyMavenFailure(String output, String expectedHost) {
        for (Object[] entry : FAILURE_PATTERNS) {
            Pattern pattern = (Pattern) entry[0];
            FailureType type = (FailureType) entry[1];
            Matcher match = pattern.matcher(output);
            if (match.find()) {
                int lineStart = output.lastIndexOf('\n', match.start()) + 1;
                int lineEnd = output.indexOf('\n', match.end());
                String failureLine = output.substring(lineStart, lineEnd < 0 ? output.length() : lineEnd);
                boolean aboutExpectedHost = mentionsHost(failureLine, expectedHost);
                String knownHost = aboutExpectedHost || mentionsHost(failureLine, "repo.maven.apache.org")
                        || failureLine.contains("org.apache.maven.plugins") ? expectedHost : null;
                return classification(type, aboutExpectedHost, knownHost);
            }
        }
        return classification(FailureType.UNKNOWN, false, null);
    }

    private static boolean mentionsHost(String line, String host) {
        return host != null && !host.isBlank()
                && Pattern.compile("(?i)(?<![\\w.-])" + Pattern.quote(host) + "(?![\\w.-])")
                        .matcher(line).find();
    }

    private static FailureClassification classification(FailureType type, boolean aboutExpectedHost,
            String expectedHost) {
        String place;
        if (aboutExpectedHost) {
            place = expectedHost;
        } else if (expectedHost != null) {
            place = "a Maven plugin or Maven Central, not " + expectedHost;
        } else {
            place = "a Maven plugin, Maven Central, the SDK repository or its mirror";
        }
        return switch (type) {
            case LOCAL_TEST_SERVER -> new FailureClassification(type,
                    "The SDK's local test server is running, but cannot answer the tests' log lookups. It runs in "
                            + "the background between test runs, and after days it can lose its log index in the "
                            + "system temp folder.",
                    "Stop it with `curl -X POST http://localhost:8071/actuator/shutdown` (or the management port "
                            + "set in $HOME/utilihive/server/application-override.properties), then rerun "
                            + "connect-doctor: the next test run starts a fresh server. The troubleshooting guide's "
                            + "\"Server Shutdown\" section covers a server that will not stop.");
            case UNAUTHORIZED -> new FailureClassification(type,
                    "Credentials for " + place + " were rejected.",
                    "Check the username and password/token of the matching <server> entry in settings.xml, "
                            + "and that your Artifactory token has not expired.");
            case FORBIDDEN -> new FailureClassification(type,
                    "Access to " + place + " was denied.",
                    "Confirm your Connect license includes SDK access; see the Artifactory access section "
                            + "of the installation guide.");
            case PROXY_AUTH_REQUIRED -> new FailureClassification(type,
                    "The proxy in front of " + place + " requires authentication.",
                    "Add proxy credentials to the <proxy> entry in settings.xml.");
            case UNTRUSTED_CERTIFICATE -> new FailureClassification(type,
                    "The JDK running Maven does not trust the certificate presented by " + place + ".",
                    "If you are behind a TLS-inspecting proxy, import its root certificate into that JDK's "
                            + "truststore. See the proxy configuration section of the installation guide.");
            case UNKNOWN_HOST -> new FailureClassification(type,
                    "The host for " + place + " could not be resolved.",
                    "Check your network connection and DNS, or whether a proxy is required.");
            case NO_ROUTE -> new FailureClassification(type,
                    "The network has no route to " + place + ": it blocks direct connections.",
                    "Configure Maven's proxy with a <proxy> entry in settings.xml, or connect to the network or VPN "
                            + "that reaches it. See the proxy configuration section of the installation guide.");
            case CONNECTION_REFUSED -> new FailureClassification(type,
                    "The connection to " + place + " was refused.",
                    "Check whether a proxy is required, or whether the host and port are correct.");
            case TIMEOUT -> new FailureClassification(type,
                    "The connection to " + place + " timed out.",
                    "This often means a proxy is required but not configured.");
            case PORT_IN_USE -> new FailureClassification(type,
                    "A port the local test server needs is already in use.",
                    "Stop whatever is using the port, or change server.port and management.server.port in "
                            + "$HOME/utilihive/server/application-override.properties.");
            case UNKNOWN -> new FailureClassification(type,
                    "Maven reported an unrecognized error; its output is omitted because it may contain credentials.",
                    "Inspect the Maven error locally and redact credentials before sharing it.");
        };
    }

    private static String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------------
    // Check 7: run one example test
    // ---------------------------------------------------------------------

    // E01 deploys a local echo flow and calls it on the SDK's own test server: no stub, no
    // third-party host. E05, by contrast, calls a live public SOAP service that most
    // developer machines cannot reach, which would make the doctor fail on something outside
    // the SDK setup it checks.
    private static final String SMOKE_TEST_CLASS = "E01SimpleRestFlowTest";
    private static final Path SMOKE_TEST_SOURCE =
            Paths.get("src", "test", "kotlin", "flowexamples", "e01", SMOKE_TEST_CLASS + ".kt");
    private static final Path SMOKE_TEST_REPORT =
            Paths.get("target", "surefire-reports", "TEST-flowexamples.e01." + SMOKE_TEST_CLASS + ".xml");
    private static final Pattern TESTS_RAN = Pattern.compile(
            "(?m)^\\s*(?:\\[(?:INFO|ERROR)\\]\\s*)?Tests run:\\s*[1-9]\\d*\\b");
    private static final Pattern COMPILATION_FAILED = Pattern.compile(
            "(?i)compilation (?:error|failed|failure)|kotlin-maven-plugin.*(?:compile|test-compile)");

    static CheckResult smokeTestResult(boolean skipSmokeTest, MavenProbe probe, Path projectRoot) {
        if (skipSmokeTest) {
            return CheckResult.skipped("smoke-test", "Run an example test",
                    "Skipped: --skip-smoke-test was requested; the example test has not been verified.");
        }
        if (!probe.found()) {
            return CheckResult.skipped("smoke-test", "Run an example test", "Skipped: Maven was not found.");
        }
        return runSmokeTest(probe, projectRoot);
    }

    static List<String> smokeTestCommand() {
        return mavenCommand("-q", "test", "-Dtest=" + SMOKE_TEST_CLASS,
                "-DskipTests=false", "-Dmaven.test.skip=false");
    }

    static CheckResult runSmokeTest(MavenProbe probe, Path projectRoot) {
        return runSmokeTest(probe, projectRoot, ConnectDoctor::runProcess);
    }

    static CheckResult runSmokeTest(MavenProbe probe, Path projectRoot, ProcessRunner runner) {
        if (!Files.isRegularFile(projectRoot.resolve(SMOKE_TEST_SOURCE))) {
            return CheckResult.skipped("smoke-test", "Run an example test",
                    "Skipped: " + SMOKE_TEST_SOURCE + " is not in this project, so there is no "
                            + "example test left to run. This is expected once the example flows "
                            + "have been replaced with your own.");
        }

        ProcessResult result;
        try {
            Files.deleteIfExists(projectRoot.resolve(SMOKE_TEST_REPORT));
            result = runner.run(smokeTestCommand(), projectRoot, Duration.ofMinutes(10));
        } catch (IOException e) {
            return CheckResult.fail("smoke-test", "Run an example test",
                    "Could not prepare or run the example test.",
                    "Check that Maven is on your PATH and the example project's target directory is writable.");
        }
        if (result.timedOut()) {
            return CheckResult.fail("smoke-test", "Run an example test",
                    "`mvn test -Dtest=" + SMOKE_TEST_CLASS + "` did not finish within 10 minutes.",
                    "Run that command yourself to see where it is stuck.");
        }
        if (result.exitCode() == 0) {
            try {
                if (smokeTestPassed(projectRoot.resolve(SMOKE_TEST_REPORT))) {
                    return CheckResult.ok("smoke-test", "Run an example test", "`" + SMOKE_TEST_CLASS + "` passed.");
                }
            } catch (IllegalStateException e) {
                return CheckResult.fail("smoke-test", "Run an example test",
                        "The example test report has missing or invalid result counts.",
                        "Check the Surefire report under target/surefire-reports, then rerun connect-doctor.");
            } catch (Exception e) {
                return CheckResult.fail("smoke-test", "Run an example test",
                        "Could not read the example test report.",
                        "Check the Surefire report under target/surefire-reports, then rerun connect-doctor.");
            }
            return CheckResult.fail("smoke-test", "Run an example test",
                    "Maven exited successfully, but no passing " + SMOKE_TEST_CLASS + " test was reported.",
                    "Check whether Maven is skipping tests, then rerun connect-doctor.");
        }
        FailureClassification failure = classifyMavenFailure(result.output(), null);
        if (Files.isRegularFile(projectRoot.resolve(SMOKE_TEST_REPORT))
                || TESTS_RAN.matcher(result.output()).find()) {
            if (failure.type() == FailureType.LOCAL_TEST_SERVER || failure.type() == FailureType.PORT_IN_USE) {
                return CheckResult.fail("smoke-test", "Run an example test", failure.detail(), failure.nextStep());
            }
            return CheckResult.fail("smoke-test", "Run an example test",
                    "`" + SMOKE_TEST_CLASS + "` failed.",
                    "Inspect the test report under target/surefire-reports and the Maven test output locally.");
        }
        if (COMPILATION_FAILED.matcher(result.output()).find()) {
            return CheckResult.fail("smoke-test", "Run an example test",
                    "The example project did not compile.",
                    "Run `mvn test -Dtest=" + SMOKE_TEST_CLASS + "` locally and inspect the compiler errors.");
        }
        return CheckResult.fail("smoke-test", "Run an example test", failure.detail(), failure.nextStep());
    }

    static boolean smokeTestPassed(Path report) throws Exception {
        if (!Files.isRegularFile(report)) {
            return false;
        }
        Element suite = parseXml(report).getDocumentElement();
        if (!suite.getTagName().equals("testsuite")
                || !suite.getAttribute("name").equals("flowexamples.e01." + SMOKE_TEST_CLASS)) {
            return false;
        }
        int tests = surefireCount(suite, "tests");
        int skipped = surefireCount(suite, "skipped");
        return tests > skipped && surefireCount(suite, "errors") == 0
                && surefireCount(suite, "failures") == 0;
    }

    private static int surefireCount(Element suite, String attribute) {
        String value = suite.getAttribute(attribute);
        if (value.isBlank()) {
            throw new IllegalStateException("Missing Surefire result count: " + attribute);
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Invalid Surefire result count: " + attribute, e);
        }
    }

    // ---------------------------------------------------------------------
    // Check 8: IntelliJ hint (informational, r7)
    // ---------------------------------------------------------------------

    static CheckResult intellijHint(ProjectFacts facts, MavenProbe probe, Path userSettings) {
        String jdk = facts.requiredJdkMajor().map(String::valueOf).orElse("the SDK's required version");
        String detail = "In IntelliJ, check File > Project Structure > Project SDK is " + jdk
                + " (this JDK: " + System.getProperty("java.home") + "), and that Settings > Build Tools > Maven "
                + "points at " + (probe.found() ? probe.mavenHome() : "a Maven installation")
                + " with user settings file " + userSettings + ".";
        return CheckResult.ok("intellij-hint", "Compare with IntelliJ", detail);
    }

    // ---------------------------------------------------------------------
    // Running external processes
    // ---------------------------------------------------------------------

    record ProcessResult(int exitCode, boolean timedOut, String output) {
    }

    static ProcessResult runProcess(List<String> command, Path workingDir, Duration timeout) throws IOException {
        return runProcess(command, workingDir, timeout, null);
    }

    static ProcessResult runAccessCheckProcess(List<String> command, Path projectRoot, Duration timeout)
            throws IOException {
        // Maven derives its .mvn config from -f's temporary POM unless its base directory is set.
        return runProcess(command, projectRoot, timeout, projectRoot);
    }

    private static ProcessResult runProcess(List<String> command, Path workingDir, Duration timeout,
            Path mavenBaseDir) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        if (workingDir != null) {
            builder.directory(workingDir.toFile());
        }
        if (mavenBaseDir != null) {
            builder.environment().put("MAVEN_BASEDIR", mavenBaseDir.toAbsolutePath().toString());
        }
        Process process = builder.start();
        StringBuffer output = new StringBuffer();
        Thread reader = new Thread(() -> {
            try (Reader in = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
                char[] buffer = new char[4096];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    output.append(buffer, 0, read);
                }
            } catch (IOException ignored) {
                // The process ending closes the stream; nothing more to read.
            }
        });
        reader.setDaemon(true);
        reader.start();

        boolean finished = false;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (!finished) {
                stopProcessTree(process);
            }
        }
        boolean interrupted = Thread.interrupted();
        try {
            reader.join(Duration.ofSeconds(5).toMillis());
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (reader.isAlive()) {
            throw new IOException("Could not read complete Maven output before the timeout.");
        }
        return new ProcessResult(finished ? process.exitValue() : -1, !finished, output.toString());
    }

    static void stopProcessTree(Process process) throws IOException {
        List<ProcessHandle> descendants = process.descendants().toList();
        for (ProcessHandle child : descendants) {
            child.destroyForcibly();
        }
        process.destroyForcibly();
        try {
            process.onExit().orTimeout(10, TimeUnit.SECONDS).join();
            for (ProcessHandle child : descendants) {
                child.onExit().orTimeout(10, TimeUnit.SECONDS).join();
            }
        } catch (CompletionException e) {
            throw new IOException("Could not stop the Maven process tree before temporary-directory cleanup",
                    e.getCause());
        }
    }

    // ---------------------------------------------------------------------
    // XML helpers, used for both pom.xml and settings.xml
    // ---------------------------------------------------------------------

    static Document parseXml(Path file) throws ParserConfigurationException, SAXException, IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        try (InputStream in = Files.newInputStream(file)) {
            return builder.parse(in);
        }
    }

    static List<Element> directChildren(Element parent, String tag) {
        List<Element> result = new ArrayList<>();
        if (parent == null) {
            return result;
        }
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node instanceof Element element && element.getTagName().equals(tag)) {
                result.add(element);
            }
        }
        return result;
    }

    static Optional<Element> directChild(Element parent, String tag) {
        return directChildren(parent, tag).stream().findFirst();
    }

    static Optional<String> childText(Element parent, String tag) {
        return directChild(parent, tag).map(e -> e.getTextContent().trim());
    }

    static int parsePort(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------------
    // Small shared helpers
    // ---------------------------------------------------------------------

    static int majorVersion(String version) {
        if (version == null) {
            return -1;
        }
        Matcher m = Pattern.compile("(\\d+)").matcher(version.trim());
        if (!m.find()) {
            return -1;
        }
        int first = Integer.parseInt(m.group(1));
        // "1.8.0_x" style versions report a leading 1 for what is really Java 8.
        if (first == 1) {
            Matcher second = Pattern.compile("1\\.(\\d+)").matcher(version.trim());
            if (second.find()) {
                return Integer.parseInt(second.group(1));
            }
        }
        return first;
    }

    static String firstMatch(String text, String pattern) {
        Matcher m = Pattern.compile(pattern).matcher(text);
        return m.find() ? m.group(1).trim() : null;
    }

    // ---------------------------------------------------------------------
    // Check results and reporting
    // ---------------------------------------------------------------------

    enum Status { OK, WARN, FAIL, SKIPPED }

    record CheckResult(String id, String title, Status status, String detail, String nextStep) {
        static CheckResult ok(String id, String title, String detail) {
            return new CheckResult(id, title, Status.OK, detail, null);
        }

        static CheckResult warn(String id, String title, String detail, String nextStep) {
            return new CheckResult(id, title, Status.WARN, detail, nextStep);
        }

        static CheckResult fail(String id, String title, String detail, String nextStep) {
            return new CheckResult(id, title, Status.FAIL, detail, nextStep);
        }

        static CheckResult skipped(String id, String title, String detail) {
            return new CheckResult(id, title, Status.SKIPPED, detail, null);
        }
    }

    static void report(List<CheckResult> results, boolean json) {
        if (json) {
            System.out.println(toJson(results));
            return;
        }
        System.out.print(toText(results));
    }

    static String toText(List<CheckResult> results) {
        StringBuilder text = new StringBuilder();
        for (CheckResult r : results) {
            text.append("[").append(r.status()).append("] ").append(r.title())
                    .append(": ").append(r.detail()).append('\n');
            if (r.nextStep() != null) {
                text.append("    -> ").append(r.nextStep()).append('\n');
            }
        }
        results.stream().filter(r -> r.status() == Status.FAIL || r.status() == Status.SKIPPED)
                .findFirst().ifPresent(first -> text.append("\nconnect-doctor ")
                        .append(first.status() == Status.FAIL ? "failed" : "is incomplete")
                        .append(" at '").append(first.id()).append("' (").append(first.title())
                        .append("). See above for the next step.\n"));
        return text.toString();
    }

    static String toJson(List<CheckResult> results) {
        StringBuilder sb = new StringBuilder("[\n");
        for (int i = 0; i < results.size(); i++) {
            CheckResult r = results.get(i);
            sb.append("  {\"id\": \"").append(jsonEscape(r.id())).append("\", \"title\": \"")
                    .append(jsonEscape(r.title())).append("\", \"status\": \"").append(r.status())
                    .append("\", \"detail\": \"").append(jsonEscape(r.detail())).append("\", \"nextStep\": ")
                    .append(r.nextStep() == null ? "null" : "\"" + jsonEscape(r.nextStep()) + "\"")
                    .append("}");
            sb.append(i < results.size() - 1 ? ",\n" : "\n");
        }
        sb.append("]");
        return sb.toString();
    }

    static String jsonEscape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
