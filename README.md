# CrawlTest

Aggressive crawler simulator for load-testing **your own** site.
It finds the sitemap, plans every URL, hits them all in parallel, and compares
the first minutes of the run against the last minutes.

<div style="display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px;">
  <div>
    <strong>Reference Image 1</strong>
    <img src="/img1.png" alt="Reference Image 1" />
  </div>
  <div>
    <strong>Reference Image 2</strong>
    <img src="/img2.png" alt="Reference Image 2" />
  </div>
</div>

It crawled **73 pages in just 8 seconds**, resulting in a noticeable traffic spike in Reference Image 2.

In another test, it crawled **320 pages in under 17 seconds**, generating an unusually high traffic spike.

### Purpose

This tool is designed to help website owners identify potential security vulnerabilities, assess website performance, and evaluate how their infrastructure responds to automated requests.

### Responsible Usage

**Do not use this tool to:**

- Perform DDoS attacks or intentionally overwhelm websites.
- Disrupt website availability or normal operations.
- Generate fake analytics, traffic, or visitor statistics.
- Unnecessarily consume bandwidth or server resources.
- Conduct unauthorized or abusive testing against third-party websites.

**Important:** Use this tool responsibly and only on websites you own or have explicit permission to test. Its purpose is security assessment and performance evaluation, not service disruption.

## Run

    java CrawlTest.java https://your-site.example

## Build

    chmod +x build.sh
    ./build.sh

## Options

    -c, --concurrency N   parallel clients (default 50)
    -n, --requests N      total requests (default: number of links; higher repeats URLs)
    -e, --max-errors N    abort after N errors: 5xx, 429, timeouts, refused (default 25)
    -t, --timeout SEC     per-request timeout (default 30)
    -w, --window SEC      size of the "first" and "last" windows (default: a quarter of the run, max 120s)
        --sitemap URL     skip discovery
        --csv FILE        save every request
        --user-agent UA   default contains "crawl", so bot limiters will treat it as a bot
        --no-shuffle      crawl in sitemap order
    -y, --yes             skip the ownership prompt (not asked for localhost/.test/.local)

## Sitemap discovery

/sitemap.xml, then robots.txt `Sitemap:` lines, then the homepage (`Link` header or
`<link rel="sitemap">`), then /wp-sitemap.xml and /sitemap_index.xml.
Sitemap indexes (and .xml.gz) are followed. Only URLs on the target's own host are requested.

## Reading the report

- **First vs last window**: latency rising = the server degrades under sustained crawling.
  Latency falling = the cache warmed up (the cold start is your weak spot).
- **By sitemap group**: which kind of page is slow; cache those first.
- **Cache header**: reads X-Crawl-Guard, CF-Cache-Status, X-Cache or Age.
- **Errors** counted for the abort limit: 5xx, 429, timeouts, connection failures.

## Suggested workflow

1. Run twice: once with a bot-like user agent (tests rate limiting), once with `--user-agent "Mozilla/5.0"` (tests raw capacity).
2. Run it a second time after the first: cold vs warm cache.
3. Raise `-c` until errors start; that is your limit.

## Disclaimer

This tool is intended for educational and ethical use only. Always obtain proper authorization before scanning any website or application. The developers are not responsible for any misuse of this tool.

## Contributing

Contributions are welcome! Please fork the repository and submit a pull request with your improvements.
