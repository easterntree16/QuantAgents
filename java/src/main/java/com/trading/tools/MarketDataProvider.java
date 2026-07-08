package com.trading.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Yahoo Finance 市场数据提供者
 *
 * 直接调用 Yahoo Finance REST API 获取股票数据，无需第三方库。
 * 使用 ConcurrentHashMap 缓存结果，避免重复请求。
 *
 * 面试要点：
 * - @Component + 构造器注入：Spring DI 最佳实践
 * - ConcurrentHashMap 保证并发安全的缓存
 * - RestTemplate 用于同步 HTTP 调用
 */
@Component
public class MarketDataProvider {

    private static final Logger log = LoggerFactory.getLogger(MarketDataProvider.class);

    private static final String BASE_URL = "https://query1.finance.yahoo.com";
    private static final String USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36";

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, Object> cache = new ConcurrentHashMap<>();

    public MarketDataProvider() {
        this.restTemplate = new RestTemplate();
        this.objectMapper = new ObjectMapper();
    }

    /**
     * 获取股票基本面信息
     *
     * @param ticker 股票代码，如 AAPL
     * @return 包含财务指标的 Map，失败时返回空 Map
     */
    public Map<String, Object> getStockInfo(String ticker) {
        String cacheKey = "info_" + ticker;
        @SuppressWarnings("unchecked")
        Map<String, Object> cached = (Map<String, Object>) cache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        try {
            String url = BASE_URL + "/v10/finance/quoteSummary/" + ticker
                + "?modules=financialData,defaultKeyStatistics,assetProfile,earningsHistory";
            String body = doGet(url);
            if (body == null) {
                return Collections.emptyMap();
            }

            JsonNode root = objectMapper.readTree(body);
            JsonNode result = root.path("quoteSummary").path("result");
            if (!result.isArray() || result.isEmpty()) {
                return Collections.emptyMap();
            }
            JsonNode data = result.get(0);

            JsonNode financialData = data.path("financialData");
            JsonNode keyStats = data.path("defaultKeyStatistics");
            JsonNode assetProfile = data.path("assetProfile");

            Map<String, Object> info = new java.util.HashMap<>();
            info.put("current_price", extractDouble(financialData, "currentPrice"));
            info.put("pe_ratio", extractDouble(keyStats, "trailingPE"));
            info.put("pb_ratio", extractDouble(keyStats, "priceToBook"));
            info.put("roe", extractDouble(keyStats, "returnOnEquity"));
            info.put("revenue_growth", extractDouble(financialData, "revenueGrowth"));
            info.put("profit_margin", extractDouble(financialData, "profitMargins"));
            info.put("debt_to_equity", extractDouble(keyStats, "debtToEquity"));
            info.put("free_cash_flow", extractDouble(financialData, "freeCashflow"));
            info.put("market_cap", extractDouble(financialData, "marketCap"));
            info.put("sector", extractText(assetProfile, "sector"));
            info.put("industry", extractText(assetProfile, "industry"));

            cache.put(cacheKey, info);
            return info;
        } catch (Exception e) {
            log.warn("Failed to fetch stock info for {}: {}", ticker, e.getMessage());
            return Collections.emptyMap();
        }
    }

    /**
     * 获取历史价格数据
     *
     * @param ticker 股票代码
     * @param period 时间范围，如 1mo, 3mo, 6mo, 1y, 2y
     * @return 包含 date/open/high/low/close/volume 的 Map 列表
     */
    public List<Map<String, Object>> getHistory(String ticker, String period) {
        String cacheKey = "hist_" + ticker + "_" + period;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cached = (List<Map<String, Object>>) cache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        try {
            String url = BASE_URL + "/v8/finance/chart/" + ticker
                + "?range=" + period + "&interval=1d";
            String body = doGet(url);
            if (body == null) {
                return Collections.emptyList();
            }

            JsonNode root = objectMapper.readTree(body);
            JsonNode chart = root.path("chart").path("result");
            if (!chart.isArray() || chart.isEmpty()) {
                return Collections.emptyList();
            }

            JsonNode data = chart.get(0);
            JsonNode timestamps = data.path("timestamp");
            JsonNode quoteArray = data.path("indicators").path("quote");
            if (!quoteArray.isArray() || quoteArray.isEmpty()) {
                return Collections.emptyList();
            }
            JsonNode quote = quoteArray.get(0);
            JsonNode opens = quote.path("open");
            JsonNode highs = quote.path("high");
            JsonNode lows = quote.path("low");
            JsonNode closes = quote.path("close");
            JsonNode volumes = quote.path("volume");

            if (!timestamps.isArray()) {
                return Collections.emptyList();
            }

            List<Map<String, Object>> history = new ArrayList<>();
            for (int i = 0; i < timestamps.size(); i++) {
                long ts = timestamps.get(i).asLong();
                String date = java.time.Instant.ofEpochSecond(ts)
                    .atZone(java.time.ZoneId.systemDefault())
                    .toLocalDate().toString();

                Map<String, Object> row = new java.util.HashMap<>();
                row.put("date", date);
                row.put("open", getDoubleAtIndex(opens, i));
                row.put("high", getDoubleAtIndex(highs, i));
                row.put("low", getDoubleAtIndex(lows, i));
                row.put("close", getDoubleAtIndex(closes, i));
                row.put("volume", getLongAtIndex(volumes, i));
                history.add(row);
            }

            cache.put(cacheKey, history);
            return history;
        } catch (Exception e) {
            log.warn("Failed to fetch history for {} ({}): {}", ticker, period, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * 获取当前市场价格
     *
     * @param ticker 股票代码
     * @return 当前价格，失败时返回 0
     */
    public double getCurrentPrice(String ticker) {
        String cacheKey = "price_" + ticker;
        Object cached = cache.get(cacheKey);
        if (cached instanceof Double d) {
            return d;
        }

        try {
            String url = BASE_URL + "/v8/finance/chart/" + ticker + "?range=1d&interval=1d";
            String body = doGet(url);
            if (body == null) {
                return 0.0;
            }

            JsonNode root = objectMapper.readTree(body);
            JsonNode chart = root.path("chart").path("result");
            if (!chart.isArray() || chart.isEmpty()) {
                return 0.0;
            }

            JsonNode meta = chart.get(0).path("meta");
            double price = meta.path("regularMarketPrice").asDouble(0.0);
            cache.put(cacheKey, price);
            return price;
        } catch (Exception e) {
            log.warn("Failed to fetch price for {}: {}", ticker, e.getMessage());
            return 0.0;
        }
    }

    /**
     * 获取股票相关新闻标题
     *
     * @param ticker 股票代码
     * @return 新闻标题列表，失败时返回空列表
     */
    public List<String> getNews(String ticker) {
        String cacheKey = "news_" + ticker;
        @SuppressWarnings("unchecked")
        List<String> cached = (List<String>) cache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        try {
            String url = BASE_URL + "/v1/finance/search?q=" + ticker + "&newsCount=20";
            String body = doGet(url);
            if (body == null) {
                return Collections.emptyList();
            }

            JsonNode root = objectMapper.readTree(body);
            JsonNode news = root.path("news");
            if (!news.isArray()) {
                return Collections.emptyList();
            }

            List<String> headlines = new ArrayList<>();
            for (JsonNode item : news) {
                String title = item.path("title").asText("");
                if (!title.isEmpty()) {
                    headlines.add(title);
                }
            }

            cache.put(cacheKey, headlines);
            return headlines;
        } catch (Exception e) {
            log.warn("Failed to fetch news for {}: {}", ticker, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * 清除所有缓存
     */
    public void clearCache() {
        cache.clear();
    }

    // --- private helpers ---

    private String doGet(String url) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("User-Agent", USER_AGENT);
            HttpEntity<Void> entity = new HttpEntity<>(headers);
            ResponseEntity<String> response = restTemplate.exchange(
                url, HttpMethod.GET, entity, String.class
            );
            return response.getBody();
        } catch (Exception e) {
            log.warn("HTTP GET failed for {}: {}", url, e.getMessage());
            return null;
        }
    }

    private double extractDouble(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return Double.NaN;
        }
        return value.asDouble(Double.NaN);
    }

    private String extractText(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return "N/A";
        }
        return value.asText("N/A");
    }

    private double getDoubleAtIndex(JsonNode array, int index) {
        if (array == null || !array.isArray() || index >= array.size()) {
            return 0.0;
        }
        JsonNode value = array.get(index);
        return value.isNull() ? 0.0 : value.asDouble(0.0);
    }

    private long getLongAtIndex(JsonNode array, int index) {
        if (array == null || !array.isArray() || index >= array.size()) {
            return 0L;
        }
        JsonNode value = array.get(index);
        return value.isNull() ? 0L : value.asLong(0L);
    }
}
