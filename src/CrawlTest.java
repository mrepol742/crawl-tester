import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;
import java.util.zip.GZIPInputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

public class CrawlTest {

    static String target;
    static int concurrency = 50;
    static int requests = -1; // -1 = number of links
    static int maxErrors = 25;
    static int timeoutSec = 30;
    static int windowSec = -1; // -1 = auto
    static int maxSitemaps = 500;
    static int maxUrls = 200_000;
    static boolean shuffle = true;
    static String userAgent =
        "Mozilla/5.0 (compatible; CrawlTest/1.0; +stress-test)";
    static String sitemapOverride;
    static String csvPath;
    static boolean yes = false;

    record Link(String url, String group) {}

    record Result(
        long startMs,
        long latencyMs,
        int status,
        String group,
        String url,
        String cache,
        String error
    ) {}

    static HttpClient client;
    static String host;
    static final List<Result> results = Collections.synchronizedList(
        new ArrayList<>()
    );

    public static void main(String[] a) throws Exception {
        parseArgs(a);
        URI base = URI.create(target);
        host = base.getHost();
        client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

        System.out.println("== CrawlTest: " + target);
        if (!yes && !isLocal(host)) {
            System.out.print(
                "This sends heavy traffic. Do you own or have permission to test " +
                    host +
                    "? [y/N] "
            );
            String ans = new BufferedReader(
                new InputStreamReader(System.in)
            ).readLine();
            if (ans == null || !ans.trim().toLowerCase().startsWith("y")) {
                System.out.println("Aborted.");
                return;
            }
        }

        // discover sitemap
        List<String> roots = discoverSitemaps(base);
        if (roots.isEmpty()) {
            System.out.println(
                "No sitemap found (tried /sitemap.xml, robots.txt, homepage). Use --sitemap URL."
            );
            System.exit(2);
        }

        // expand sitemap index files
        List<Link> links = expand(roots);
        if (links.isEmpty()) {
            System.out.println("Sitemaps contained no URLs on " + host);
            System.exit(2);
        }
        Set<String> seen = new LinkedHashSet<>();
        links.removeIf(l -> !seen.add(l.url));
        System.out.println("Planned " + links.size() + " unique URLs");

        // build the plan
        if (shuffle) Collections.shuffle(links);
        int total = requests < 0 ? links.size() : requests;
        List<Link> plan = new ArrayList<>(total);
        for (int i = 0; i < total; i++) plan.add(links.get(i % links.size()));
        System.out.println(
            "Requests: " +
                total +
                ", concurrency: " +
                concurrency +
                ", abort after " +
                maxErrors +
                " errors, timeout " +
                timeoutSec +
                "s"
        );

        crawl(plan);
    }

    static void crawl(List<Link> plan) throws Exception {
        AtomicInteger next = new AtomicInteger(),
            errors = new AtomicInteger(),
            done = new AtomicInteger();
        AtomicBoolean abort = new AtomicBoolean();

        long t0 = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);

        CountDownLatch latch = new CountDownLatch(concurrency);

        for (int w = 0; w < concurrency; w++) pool.submit(() -> {
            try {
                int i;
                while (
                    !abort.get() && (i = next.getAndIncrement()) < plan.size()
                ) {
                    Link l = plan.get(i);
                    long s = System.nanoTime();
                    int status = 0;
                    String cache = "",
                        err = null;
                    try {
                        HttpResponse<Void> r = client.send(
                            HttpRequest.newBuilder(URI.create(l.url))
                                .timeout(Duration.ofSeconds(timeoutSec))
                                .header("User-Agent", userAgent)
                                .header(
                                    "Accept",
                                    "text/html,application/xml;q=0.9,*/*;q=0.8"
                                )
                                .GET()
                                .build(),
                            HttpResponse.BodyHandlers.discarding()
                        );
                        status = r.statusCode();
                        cache = r
                            .headers()
                            .firstValue("x-crawl-guard")
                            .orElse(
                                r
                                    .headers()
                                    .firstValue("cf-cache-status")
                                    .orElse(
                                        r
                                            .headers()
                                            .firstValue("x-cache")
                                            .orElse(
                                                r
                                                    .headers()
                                                    .firstValue(
                                                        "x-cache-status"
                                                    )
                                                    .orElse(
                                                        r
                                                            .headers()
                                                            .firstValue("age")
                                                            .map(v -> "AGE")
                                                            .orElse("-")
                                                    )
                                            )
                                    )
                            );
                    } catch (HttpTimeoutException e) {
                        err = "timeout";
                    } catch (Exception e) {
                        err = e.getClass().getSimpleName();
                    }

                    long lat = (System.nanoTime() - s) / 1_000_000;
                    boolean isErr =
                        err != null || status >= 500 || status == 429;

                    results.add(
                        new Result(
                            (s - t0) / 1_000_000,
                            lat,
                            status,
                            l.group,
                            l.url,
                            cache,
                            err
                        )
                    );

                    int d = done.incrementAndGet();

                    if (
                        isErr &&
                        errors.incrementAndGet() >= maxErrors &&
                        abort.compareAndSet(false, true)
                    ) System.out.println(
                        "\n!! ABORT: reached " + maxErrors + " errors"
                    );

                    if (d % 100 == 0 || d == plan.size()) System.out.printf(
                        "\r  %d/%d done, %d errors, %.0fs",
                        d,
                        plan.size(),
                        errors.get(),
                        (System.nanoTime() - t0) / 1e9
                    );
                }
            } finally {
                latch.countDown();
            }
        });

        latch.await();
        pool.shutdown();
        long wall = (System.nanoTime() - t0) / 1_000_000;
        System.out.println();

        report(wall, abort.get(), plan.size());
    }

    static void report(
        long wallMs,
        boolean aborted,
        int planned
    ) throws IOException {
        List<Result> all = new ArrayList<>(results);
        all.sort(Comparator.comparingLong(r -> r.startMs));

        if (all.isEmpty()) {
            System.out.println("No results.");
            return;
        }

        if (csvPath != null) try (
            PrintWriter w = new PrintWriter(csvPath, StandardCharsets.UTF_8)
        ) {
            w.println("start_ms,latency_ms,status,group,cache,error,url");
            for (Result r : all)
                w.printf(
                    "%d,%d,%d,%s,%s,%s,%s%n",
                    r.startMs,
                    r.latencyMs,
                    r.status,
                    r.group,
                    r.cache,
                    r.error == null ? "" : r.error,
                    r.url
                );
        }

        long endMs = all.get(all.size() - 1).startMs;
        long winMs =
            windowSec > 0
                ? windowSec * 1000L
                : Math.min(120_000L, Math.max(1, wallMs / 4));
        boolean clamped = winMs > wallMs / 2;

        if (clamped) winMs = Math.max(1, wallMs / 2); // first and last must never overlap

        String winLabel =
            winMs >= 10_000
                ? winMs / 1000 + "s"
                : String.format("%.1fs", winMs / 1000.0);
        System.out.println("\n================ RESULTS ================");
        System.out.printf(
            "Sent %d of %d planned requests in %.1fs (%.1f req/s)%s%n",
            all.size(),
            planned,
            wallMs / 1000.0,
            (all.size() * 1000.0) / wallMs,
            aborted ? "  [ABORTED]" : ""
        );

        Map<String, Integer> codes = new TreeMap<>();
        for (Result r : all)
            codes.merge(
                r.error != null ? r.error : String.valueOf(r.status),
                1,
                Integer::sum
            );
        System.out.println("Status: " + codes);

        Map<String, Integer> cache = new TreeMap<>();
        for (Result r : all)
            cache.merge(r.cache.isEmpty() ? "-" : r.cache, 1, Integer::sum);
        System.out.println("Cache header: " + cache);

        final long fw = winMs;
        List<Result> first = all
            .stream()
            .filter(r -> r.startMs < fw)
            .toList();
        List<Result> last = all
            .stream()
            .filter(r -> r.startMs >= endMs - fw)
            .toList();
        System.out.printf(
            "%nFirst %s vs last %s of the run (by request start time)%n",
            winLabel,
            winLabel
        );
        System.out.printf(
            "  %-8s %7s %8s %8s %8s %8s %7s%n",
            "",
            "reqs",
            "avg ms",
            "p50",
            "p95",
            "max",
            "errors"
        );

        line("first", first);
        line("last", last);
        line("overall", all);

        double fa = avg(ok(first)),
            la = avg(ok(last));
        if (clamped) System.out.println(
            "  (run was shorter than the requested window; shrunk to half the run so the two never overlap)"
        );

        // timeline
        System.out.println("\nTimeline (avg latency of successful responses)");
        int buckets = (int) Math.min(10, Math.max(1, wallMs / 1000));
        long size = Math.max(1, (endMs + buckets) / buckets);
        double maxAvg = 1;
        double[] avgs = new double[buckets];
        int[] counts = new int[buckets],
            errs = new int[buckets];
        for (int b = 0; b < buckets; b++) {
            final int bb = b;
            List<Result> in = all
                .stream()
                .filter(
                    r -> Math.min(buckets - 1, (int) (r.startMs / size)) == bb
                )
                .toList();
            avgs[b] = avg(ok(in));
            counts[b] = in.size();
            errs[b] = (int) in.stream().filter(CrawlTest::isErr).count();
            maxAvg = Math.max(maxAvg, avgs[b]);
        }
        for (int b = 0; b < buckets; b++) System.out.printf(
            "  %5.1fs %-30s %6.0f ms  (%d reqs, %d err)%n",
            (b * size) / 1000.0,
            "#".repeat((int) ((avgs[b] / maxAvg) * 30)),
            avgs[b],
            counts[b],
            errs[b]
        );

        // per-sitemap group
        System.out.println("\nBy sitemap group (slowest first)");
        System.out.printf(
            "  %-34s %6s %8s %8s %7s%n",
            "group",
            "reqs",
            "avg ms",
            "p95",
            "errors"
        );
        Map<String, List<Result>> groups = new HashMap<>();
        for (Result r : all)
            groups.computeIfAbsent(r.group, k -> new ArrayList<>()).add(r);
        List<Map.Entry<String, List<Result>>> sorted = new ArrayList<>(
            groups.entrySet()
        );
        sorted.sort((x, y) ->
            Double.compare(avg(y.getValue()), avg(x.getValue()))
        );
        for (var e : sorted)
            System.out.printf(
                "  %-34s %6d %8.0f %8d %7d%n",
                trunc(e.getKey(), 34),
                e.getValue().size(),
                avg(e.getValue()),
                pct(e.getValue(), 95),
                e.getValue().stream().filter(CrawlTest::isErr).count()
            );

        System.out.println("\nSlowest 5 URLs");
        all.stream()
            .sorted((x, y) -> Long.compare(y.latencyMs, x.latencyMs))
            .limit(5)
            .forEach(r ->
                System.out.printf(
                    "  %6d ms  %s  %s%n",
                    r.latencyMs,
                    r.error != null ? r.error : r.status,
                    r.url
                )
            );

        System.out.println("\n================ SUGGESTIONS ================");
        List<String> tips = new ArrayList<>();
        long errCount = all.stream().filter(CrawlTest::isErr).count();
        long timeouts = all
            .stream()
            .filter(r -> "timeout".equals(r.error))
            .count();
        long s503 = all
                .stream()
                .filter(r -> r.status == 503)
                .count(),
            s429 = all
                .stream()
                .filter(r -> r.status == 429)
                .count();
        long s5xx = all
            .stream()
            .filter(r -> r.status >= 500 && r.status != 503)
            .count();
        long conn = all
            .stream()
            .filter(r -> r.error != null && !"timeout".equals(r.error))
            .count();
        if (aborted) {
            if (s429 > errCount / 2) tips.add(
                "The run was aborted because the server rate-limited this tester (429). The server treats the user agent as a bot. To measure raw capacity instead, run again with --user-agent \"Mozilla/5.0\" (only on your own site)."
            );
            else if (s503 > errCount / 2) tips.add(
                "The run was aborted by 503s: your concurrency cap is shedding load. That protects the database, but real visitors would see it too. Compare with a lower --concurrency."
            );
            else tips.add(
                "The run was aborted by the error limit: the server could not take " +
                    concurrency +
                    " parallel clients. Re-test with a lower --concurrency to find where it stops breaking."
            );
        }
        if (fa > 0 && la > fa * 1.5 && last.size() > 5) tips.add(
            String.format(
                "Latency grew %.1fx from the first to the last window (%.0f -> %.0f ms): the server slows down under sustained crawling. Needs caching, or a lower PHP/MySQL concurrency cap.",
                la / fa,
                fa,
                la
            )
        );
        else if (fa > 0 && la < fa * 0.6 && first.size() > 5) tips.add(
            String.format(
                "Latency fell %.1fx over the run (%.0f -> %.0f ms): the cache warmed up. The cold start is the weak point; consider warming the cache after deploys.",
                fa / la,
                fa,
                la
            )
        );
        else if (fa > 0 && !all.isEmpty()) tips.add(
            "Latency stayed steady between the first and last window."
        );
        if (s429 > 0) tips.add(
            s429 +
                " responses were 429 (rate limited). If this is your protection plugin, it is working; if real search bots would be hit, raise the per-IP limit."
        );
        if (s503 > 0) tips.add(
            s503 +
                " responses were 503 (busy). Concurrency cap reached; raise it only if CPU and MySQL have headroom, otherwise this is the safe behaviour."
        );
        if (s5xx > 0) tips.add(
            s5xx +
                " responses were 500/502/504 or similar: PHP workers, the database or the proxy is failing under load. Check the PHP-FPM max_children and MySQL max_connections."
        );
        if (timeouts > 0) tips.add(
            timeouts +
                " requests timed out (>" +
                timeoutSec +
                "s): requests are queueing. Typical cause is too few PHP workers or slow SQL."
        );
        if (conn > 0) tips.add(
            conn +
                " connection failures: the web server dropped connections (worker limit or firewall)."
        );
        double overall = avg(all);
        for (var e : sorted) {
            List<Result> g = e.getValue();
            if (
                g.size() >= 5 && avg(g) > overall * 1.8 && avg(g) > 300
            ) tips.add(
                String.format(
                    "Group '%s' averages %.0f ms (overall %.0f ms): cache this first, or look for slow queries on those pages.",
                    e.getKey(),
                    avg(g),
                    overall
                )
            );
        }
        boolean hasCacheInfo = cache
            .keySet()
            .stream()
            .anyMatch(k -> !k.equals("-"));
        long hits = all
            .stream()
            .filter(
                r ->
                    r.cache.equals("HIT") ||
                    r.cache.equals("STALE") ||
                    r.cache.equals("AGE")
            )
            .count();
        if (!hasCacheInfo) tips.add(
            "No cache headers were seen (X-Crawl-Guard, CF-Cache-Status, X-Cache, Age), so the report cannot tell cached from uncached pages. Add a page cache or a header that exposes it."
        );
        else if (hits < all.size() * 0.5 && errCount < all.size() / 2) tips.add(
            String.format(
                "Only %.0f%% of responses were cache hits. Run it a second time: the difference between the two runs is what a warm cache buys you.",
                (hits * 100.0) / all.size()
            )
        );
        if (tips.isEmpty()) tips.add(
            "No problems found at this load. Raise --concurrency or --requests to push harder."
        );
        for (String t : tips) System.out.println(" * " + t);
        if (csvPath != null) System.out.println(
            "\nRaw data written to " + csvPath
        );
    }

    static void line(String name, List<Result> l) {
        List<Result> good = ok(l);
        System.out.printf(
            "  %-8s %7d %8.0f %8d %8d %8d %7d%n",
            name,
            l.size(),
            avg(good),
            pct(good, 50),
            pct(good, 95),
            good
                .stream()
                .mapToLong(r -> r.latencyMs)
                .max()
                .orElse(0),
            l.stream().filter(CrawlTest::isErr).count()
        );
    }

    static boolean isErr(Result r) {
        return r.error != null || r.status >= 500 || r.status == 429;
    }

    static List<Result> ok(List<Result> l) {
        return l
            .stream()
            .filter(r -> !isErr(r))
            .toList();
    }

    static double avg(List<Result> l) {
        return l
            .stream()
            .mapToLong(r -> r.latencyMs)
            .average()
            .orElse(0);
    }

    static int pct(List<Result> l, int p) {
        if (l.isEmpty()) return 0;
        long[] v = l
            .stream()
            .mapToLong(r -> r.latencyMs)
            .sorted()
            .toArray();
        return (int) v[
            Math.min(v.length - 1, (int) Math.ceil((p / 100.0) * v.length) - 1)
        ];
    }

    static String trunc(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n - 1) + "~";
    }

    static List<String> discoverSitemaps(URI base) {
        String origin = base.getScheme() + "://" + base.getAuthority();
        if (sitemapOverride != null) {
            System.out.println("Using sitemap: " + sitemapOverride);
            return List.of(sitemapOverride);
        }
        // sitemap.xml
        String s = origin + "/sitemap.xml";
        if (looksLikeSitemap(s)) {
            System.out.println("Found sitemap at /sitemap.xml");
            return List.of(s);
        }
        // robots.txt
        List<String> found = new ArrayList<>();
        String robots = fetchText(origin + "/robots.txt");
        if (robots != null) for (String line : robots.split("\\R")) {
            Matcher m = Pattern.compile("(?i)^\\s*sitemap:\\s*(\\S+)").matcher(
                line
            );
            if (m.find()) found.add(m.group(1));
        }
        if (!found.isEmpty()) {
            System.out.println("Found sitemap(s) in robots.txt: " + found);
            return found;
        }
        // Link header and <link rel="sitemap">
        try {
            HttpResponse<String> r = client.send(
                HttpRequest.newBuilder(URI.create(origin + "/"))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("User-Agent", userAgent)
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            for (String h : r.headers().allValues("link")) {
                Matcher m = Pattern.compile(
                    "<([^>]+)>\\s*;[^,]*rel=\"?sitemap\"?",
                    Pattern.CASE_INSENSITIVE
                ).matcher(h);
                while (m.find())
                    found.add(
                        URI.create(origin + "/")
                            .resolve(m.group(1))
                            .toString()
                    );
            }
            Matcher m = Pattern.compile(
                "<link[^>]+rel=[\"']sitemap[\"'][^>]*>",
                Pattern.CASE_INSENSITIVE
            ).matcher(r.body());
            while (m.find()) {
                Matcher hm = Pattern.compile(
                    "href=[\"']([^\"']+)[\"']",
                    Pattern.CASE_INSENSITIVE
                ).matcher(m.group());
                if (hm.find()) found.add(
                    URI.create(origin + "/")
                        .resolve(hm.group(1))
                        .toString()
                );
            }
        } catch (Exception ignored) {}
        if (!found.isEmpty()) {
            System.out.println("Found sitemap(s) on homepage: " + found);
            return found;
        }
        // common fallbacks (WordPress core uses wp-sitemap.xml)
        for (String p : List.of(
            "/wp-sitemap.xml",
            "/sitemap_index.xml",
            "/sitemap-index.xml"
        ))
            if (looksLikeSitemap(origin + p)) {
                System.out.println("Found sitemap at " + p + " (fallback)");
                return List.of(origin + p);
            }
        return List.of();
    }

    static boolean looksLikeSitemap(String url) {
        String t = fetchText(url);
        return (
            t != null && (t.contains("<urlset") || t.contains("<sitemapindex"))
        );
    }

    static String fetchText(String url) {
        try {
            byte[] b = fetchBytes(url);
            return b == null ? null : new String(b, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    static byte[] fetchBytes(String url) throws Exception {
        HttpResponse<byte[]> r = client.send(
            HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("User-Agent", userAgent)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofByteArray()
        );
        if (r.statusCode() != 200) return null;
        byte[] b = r.body();
        if (
            b.length > 2 && (b[0] & 0xff) == 0x1f && (b[1] & 0xff) == 0x8b
        ) try (
            GZIPInputStream g = new GZIPInputStream(new ByteArrayInputStream(b))
        ) {
            b = g.readAllBytes();
        }
        return b;
    }

    static List<Link> expand(List<String> roots) {
        List<Link> out = new ArrayList<>();
        Deque<String> queue = new ArrayDeque<>(roots);
        Set<String> visited = new HashSet<>();
        int count = 0;
        while (!queue.isEmpty() && count < maxSitemaps) {
            String sm = queue.poll();
            if (!visited.add(sm)) continue;
            count++;
            try {
                byte[] b = fetchBytes(sm);
                if (b == null) {
                    System.out.println("  skip (not 200): " + sm);
                    continue;
                }
                DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
                f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true); // block XXE / entity bombs
                f.setFeature(
                    "http://apache.org/xml/features/disallow-doctype-decl",
                    true
                );
                f.setNamespaceAware(false);
                Document d = f
                    .newDocumentBuilder()
                    .parse(new ByteArrayInputStream(b));
                String name = groupName(sm);
                NodeList subs = d.getElementsByTagName("sitemap");
                for (int i = 0; i < subs.getLength(); i++) {
                    String loc = loc((Element) subs.item(i));
                    if (loc != null) queue.add(loc.trim());
                }
                NodeList urls = d.getElementsByTagName("url");
                int added = 0;
                for (
                    int i = 0;
                    i < urls.getLength() && out.size() < maxUrls;
                    i++
                ) {
                    String loc = loc((Element) urls.item(i));
                    if (loc == null) continue;
                    loc = loc.trim();
                    try {
                        if (host.equalsIgnoreCase(URI.create(loc).getHost())) {
                            out.add(new Link(loc, name));
                            added++;
                        }
                    } catch (Exception ignored) {}
                }
                System.out.println(
                    "  " +
                        sm +
                        (subs.getLength() > 0
                            ? "  -> " + subs.getLength() + " sub-sitemaps"
                            : "  -> " + added + " URLs")
                );
            } catch (Exception e) {
                System.out.println(
                    "  failed to parse " + sm + ": " + e.getMessage()
                );
            }
        }
        if (!queue.isEmpty()) System.out.println(
            "  (stopped at --max-sitemaps " + maxSitemaps + ")"
        );
        return out;
    }

    static String loc(Element e) {
        NodeList n = e.getElementsByTagName("loc");
        return n.getLength() == 0 ? null : n.item(0).getTextContent();
    }

    static String groupName(String sitemapUrl) {
        String p = URI.create(sitemapUrl).getPath();
        String f = p
            .substring(p.lastIndexOf('/') + 1)
            .replaceAll("\\.(xml|gz)", "")
            .replaceAll("[-_]?\\d+$", "");
        return f.isEmpty() ? "sitemap" : f;
    }

    static boolean isLocal(String h) {
        return (
            h.equals("localhost") ||
            h.startsWith("127.") ||
            h.equals("::1") ||
            h.endsWith(".local") ||
            h.endsWith(".test")
        );
    }

    static void parseArgs(String[] a) {
        if (a.length == 0 || a[0].equals("-h") || a[0].equals("--help")) {
            usage();
            System.exit(a.length == 0 ? 1 : 0);
        }
        try {
            for (int i = 0; i < a.length; i++) {
                switch (a[i]) {
                    case "-c", "--concurrency" -> concurrency = Math.max(
                        1,
                        Integer.parseInt(a[++i])
                    );
                    case "-n", "--requests" -> requests = Integer.parseInt(
                        a[++i]
                    );
                    case "-e", "--max-errors" -> maxErrors = Math.max(
                        1,
                        Integer.parseInt(a[++i])
                    );
                    case "-t", "--timeout" -> timeoutSec = Integer.parseInt(
                        a[++i]
                    );
                    case "-w", "--window" -> windowSec = Integer.parseInt(
                        a[++i]
                    );
                    case "--sitemap" -> sitemapOverride = a[++i];
                    case "--csv" -> csvPath = a[++i];
                    case "--user-agent" -> userAgent = a[++i];
                    case "--max-sitemaps" -> maxSitemaps = Integer.parseInt(
                        a[++i]
                    );
                    case "--max-urls" -> maxUrls = Integer.parseInt(a[++i]);
                    case "--no-shuffle" -> shuffle = false;
                    case "-y", "--yes" -> yes = true;
                    default -> {
                        if (
                            a[i].startsWith("-")
                        ) throw new IllegalArgumentException(
                            "Unknown option " + a[i]
                        );
                        target = a[i];
                    }
                }
            }
        } catch (RuntimeException e) {
            System.out.println("Bad arguments: " + e.getMessage());
            usage();
            System.exit(1);
        }
        if (target == null) {
            usage();
            System.exit(1);
        }
        if (!target.matches("(?i)^https?://.*")) target = "https://" + target;
        if (
            !target.endsWith("/") && URI.create(target).getPath().isEmpty()
        ) target += "/";
    }

    static void usage() {
        System.out.println(
            """
            Usage: java CrawlTest.java <site-url> [options]

              -c, --concurrency N   parallel clients (default 50)
              -n, --requests N      total requests (default: number of links; more repeats URLs)
              -e, --max-errors N    abort after N errors: 5xx, 429, timeouts, refused (default 25)
              -t, --timeout SEC     per-request timeout (default 30)
              -w, --window SEC      size of the "first" and "last" windows (default: auto)
                  --sitemap URL     skip discovery and use this sitemap
                  --csv FILE        save every request to a CSV
                  --user-agent UA   default looks like a generic crawler
                  --no-shuffle      crawl in sitemap order instead of random order
                  --max-sitemaps N  (default 500)    --max-urls N  (default 200000)
              -y, --yes             skip the "do you own this site" prompt

            Sitemap discovery order: /sitemap.xml, robots.txt, homepage <link>/Link header,
            then /wp-sitemap.xml and /sitemap_index.xml. Sitemap indexes are followed.
            Only URLs on the same host as <site-url> are requested. Test your own sites only.
            """
        );
    }
}
