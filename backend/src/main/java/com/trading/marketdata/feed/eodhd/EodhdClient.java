package com.trading.marketdata.feed.eodhd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.StringJoiner;

/**
 * EODHD REST 클라이언트. 응답 원본(바이트)과 해석한 레코드를 함께 돌려준다 (원본은 tb_raw_payload에 불변 보관).
 * <ul>
 *   <li>OHLC는 원가격(분할·배당 미반영), volume은 분할 반영, adjusted_close는 분할+배당 반영 (EODHD 방법론).</li>
 *   <li>정정은 기존 값을 덮어쓰고 이력이 없다. 그래서 우리가 받은 원본을 보관하고 바뀐 값을 revision으로 쌓는다.</li>
 *   <li>API 토큰은 요청 기록(requestRef)·로그에 남기지 않는다.</li>
 * </ul>
 */
public class EodhdClient {

    /** URI → 응답 본문. 시험에서는 가짜로 바꾼다. */
    @FunctionalInterface
    public interface Transport {
        byte[] get(URI uri) throws IOException, InterruptedException;
    }

    public record Fetched<T>(String requestRef, byte[] body, List<T> records) {}

    /** EODHD 일봉 행. volume은 EODHD 값 그대로(분할 반영). */
    public record EodRow(String symbol, LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                         BigDecimal close, BigDecimal adjustedClose, long volume) {}

    /** 분할: ratio = 새 주식 수 / 옛 주식 수 (4:1 분할 = 4, 1:8 병합 = 0.125). */
    public record SplitRow(String symbol, LocalDate exDate, BigDecimal ratio) {}

    /** 배당: 원래 주당 금액(분할 미반영)을 우선 쓴다. */
    public record DividendRow(String symbol, LocalDate exDate, BigDecimal amount, String currency) {}

    public static class EodhdException extends RuntimeException {
        private final int status;

        public EodhdException(String message, int status) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    private static final int MAX_ATTEMPTS = 4;

    private final String baseUrl;
    private final String apiKey;
    private final Transport transport;
    private final ObjectMapper json;

    public EodhdClient(String baseUrl, String apiKey, Transport transport, ObjectMapper json) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.transport = transport;
        this.json = json;
    }

    /** 기본 HTTP 전송: 시스템 프록시 설정을 따르고, 429·5xx·네트워크 오류는 물러났다가 다시 시도한다. */
    public static Transport httpTransport(Duration timeout) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
                .proxy(ProxySelector.getDefault()).followRedirects(HttpClient.Redirect.NORMAL).build();
        return uri -> {
            IOException last = null;
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                try {
                    HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(uri).timeout(timeout)
                            .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                    int s = r.statusCode();
                    if (s == 200) return r.body();
                    if (s != 429 && s < 500) {
                        String hint = s == 401 || s == 403
                                ? " (token wrong, or the request needs a paid plan: the free plan has no bulk API and only 1 year of history)"
                                : "";
                        throw new EodhdException("EODHD HTTP " + s + " for " + redact(uri) + hint, s);
                    }
                    last = new IOException("EODHD HTTP " + s + " for " + redact(uri));
                } catch (IOException e) {
                    last = new IOException(e.getClass().getSimpleName() + " for " + redact(uri), e);
                }
                if (attempt < MAX_ATTEMPTS) Thread.sleep(2_000L * attempt * attempt);
            }
            throw last;
        };
    }

    /** 한 세션의 일봉 (거래소 전체 일괄 API, 지정 종목만). 요청 비용 100 + 종목 수. */
    public Fetched<EodRow> bulkEod(LocalDate date, Collection<String> symbols) {
        StringJoiner codes = new StringJoiner(",");
        symbols.stream().sorted().forEach(s -> codes.add(EodhdSymbols.toEodhd(s)));
        String path = "/eod-bulk-last-day/US";
        String query = "date=" + date + "&symbols=" + enc(codes.toString());
        byte[] body = get(path, query);
        List<EodRow> rows = new ArrayList<>();
        for (JsonNode n : array(body)) {
            rows.add(eodRow(EodhdSymbols.fromEodhdCode(n.path("code").asText()), n));
        }
        return new Fetched<>(ref(path, "date=" + date + "&symbols=" + symbols.size()), body, rows);
    }

    /** 한 날짜의 분할 (거래소 전체). */
    public Fetched<SplitRow> bulkSplits(LocalDate date) {
        String path = "/eod-bulk-last-day/US";
        byte[] body = get(path, "type=splits&date=" + date);
        List<SplitRow> rows = new ArrayList<>();
        for (JsonNode n : array(body)) {
            rows.add(new SplitRow(EodhdSymbols.fromEodhdCode(n.path("code").asText()),
                    LocalDate.parse(n.path("date").asText()), parseSplit(n.path("split").asText())));
        }
        return new Fetched<>(ref(path, "type=splits&date=" + date), body, rows);
    }

    /** 한 날짜의 배당 (거래소 전체). */
    public Fetched<DividendRow> bulkDividends(LocalDate date) {
        String path = "/eod-bulk-last-day/US";
        byte[] body = get(path, "type=dividends&date=" + date);
        List<DividendRow> rows = new ArrayList<>();
        for (JsonNode n : array(body)) {
            rows.add(dividendRow(EodhdSymbols.fromEodhdCode(n.path("code").asText()), n, "dividend"));
        }
        return new Fetched<>(ref(path, "type=dividends&date=" + date), body, rows);
    }

    /** 한 종목의 기간 일봉. */
    public Fetched<EodRow> eod(String symbol, LocalDate from, LocalDate to) {
        String path = "/eod/" + EodhdSymbols.toEodhd(symbol);
        String query = "from=" + from + "&to=" + to + "&period=d&order=a";
        byte[] body = get(path, query);
        List<EodRow> rows = new ArrayList<>();
        for (JsonNode n : array(body)) rows.add(eodRow(symbol, n));
        return new Fetched<>(ref(path, query), body, rows);
    }

    /** 한 종목의 분할 전체 이력. */
    public Fetched<SplitRow> splits(String symbol) {
        String path = "/splits/" + EodhdSymbols.toEodhd(symbol);
        byte[] body = get(path, "");
        List<SplitRow> rows = new ArrayList<>();
        for (JsonNode n : array(body)) {
            rows.add(new SplitRow(symbol, LocalDate.parse(n.path("date").asText()), parseSplit(n.path("split").asText())));
        }
        return new Fetched<>(ref(path, ""), body, rows);
    }

    /** 한 종목의 배당 이력. */
    public Fetched<DividendRow> dividends(String symbol, LocalDate from) {
        String path = "/div/" + EodhdSymbols.toEodhd(symbol);
        String query = "from=" + from;
        byte[] body = get(path, query);
        List<DividendRow> rows = new ArrayList<>();
        for (JsonNode n : array(body)) rows.add(dividendRow(symbol, n, "value"));
        return new Fetched<>(ref(path, query), body, rows);
    }

    // ---------------------------------------------------------------- 해석

    /** "2.000000/1.000000" → 2 (새/옛). 형식이 다르면 예외. */
    static BigDecimal parseSplit(String s) {
        String[] p = s.trim().split("/");
        if (p.length != 2) throw new IllegalArgumentException("unexpected split format: " + s);
        BigDecimal num = new BigDecimal(p[0].trim()), den = new BigDecimal(p[1].trim());
        if (num.signum() <= 0 || den.signum() <= 0) throw new IllegalArgumentException("non-positive split: " + s);
        return num.divide(den, 6, RoundingMode.HALF_UP);
    }

    private static EodRow eodRow(String symbol, JsonNode n) {
        return new EodRow(symbol, LocalDate.parse(n.path("date").asText()), num(n, "open"), num(n, "high"),
                num(n, "low"), num(n, "close"), num(n, "adjusted_close"),
                n.path("volume").isMissingNode() || n.path("volume").isNull() ? 0L
                        : new BigDecimal(n.path("volume").asText("0")).setScale(0, RoundingMode.HALF_UP).longValueExact());
    }

    private static DividendRow dividendRow(String symbol, JsonNode n, String adjustedField) {
        BigDecimal unadjusted = optNum(n, "unadjustedValue");
        BigDecimal amount = unadjusted != null && unadjusted.signum() > 0 ? unadjusted : num(n, adjustedField);
        String currency = n.path("currency").asText("USD");
        return new DividendRow(symbol, LocalDate.parse(n.path("date").asText()), amount,
                currency.isBlank() ? "USD" : currency);
    }

    private static BigDecimal num(JsonNode n, String field) {
        BigDecimal v = optNum(n, field);
        if (v == null) throw new IllegalArgumentException("missing " + field + " in " + n);
        return v;
    }

    private static BigDecimal optNum(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) return null;
        String t = v.asText().trim();
        if (t.isEmpty() || "NA".equalsIgnoreCase(t)) return null;
        return new BigDecimal(t);
    }

    private List<JsonNode> array(byte[] body) {
        try {
            JsonNode root = json.readTree(body);
            if (root == null || root.isNull()) return List.of();
            if (!root.isArray()) throw new EodhdException("expected JSON array, got: " + abbreviate(body), 200);
            List<JsonNode> out = new ArrayList<>(root.size());
            root.forEach(out::add);
            return out;
        } catch (IOException e) {
            throw new EodhdException("invalid JSON from EODHD: " + abbreviate(body), 200);
        }
    }

    private byte[] get(String path, String query) {
        String q = (query.isEmpty() ? "" : query + "&") + "fmt=json&api_token=" + enc(apiKey);
        URI uri = URI.create(baseUrl + path + "?" + q);
        try {
            return transport.get(uri);
        } catch (IOException e) {
            throw new EodhdException(e.getMessage(), 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EodhdException("interrupted: " + ref(path, query), 0);
        }
    }

    private static String ref(String path, String query) {
        return "eodhd:" + path + (query.isEmpty() ? "" : "?" + query);
    }

    static String redact(URI uri) {
        return uri.toString().replaceAll("api_token=[^&]*", "api_token=***");
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String abbreviate(byte[] body) {
        String s = new String(body, StandardCharsets.UTF_8);
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
