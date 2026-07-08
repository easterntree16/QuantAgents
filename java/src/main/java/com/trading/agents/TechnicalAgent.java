package com.trading.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.model.AnalysisResult;
import com.trading.model.TradingState;
import com.trading.tools.MarketDataProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 技术分析Agent - 基于历史价格计算技术指标
 *
 * 面试要点：
 * - SMA/RSI/MACD/Bollinger 经典技术指标内联计算
 * - 避免外部依赖，纯Java实现
 * - Spring AI ChatClient 调用LLM进行综合评分
 */
@Component
public class TechnicalAgent implements TradingAgent {

    private static final Logger log = LoggerFactory.getLogger(TechnicalAgent.class);

    private static final String SYSTEM_PROMPT = """
        你是一位资深的技术分析师。你的任务是基于以下技术指标，给出股票的技术面评分和交易信号。

        评分标准 (1-10分):
        - MACD: 金叉(histogram>0且上升)(+2), 死叉(histogram<0且下降)(-2)
        - RSI: 30-70正常区间(+1), <30超卖可能反弹(+2), >70超买可能回调(-2)
        - 布林带: 价格在中轨附近(+1), 触及下轨(+2超卖), 触及上轨(-1超买)
        - 均线: 价格>SMA20>SMA50多头排列(+2), 反之空头排列(-2)
        - 成交量: 放量上涨(+1), 缩量下跌(+1), 放量下跌(-2)

        请输出JSON格式:
        {"score": <1-10的综合评分>, "signal": "<BUY/SELL/HOLD>", "reasoning": "<100字以内的技术面分析理由>"}
        """;

    private final ChatClient chatClient;
    private final MarketDataProvider marketData;
    private final ObjectMapper objectMapper;

    public TechnicalAgent(ChatClient.Builder builder, MarketDataProvider marketData) {
        this.chatClient = builder.build();
        this.marketData = marketData;
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public String name() { return "technical"; }

    @Override
    public void process(TradingState state) {
        String ticker = state.getTicker();

        try {
            List<Map<String, Object>> history = marketData.getHistory(ticker, "6mo");
            if (history.isEmpty()) {
                log.warn("No history data for {}, using fallback", ticker);
                state.addAnalysis(new AnalysisResult(name(), ticker, 5.0, "HOLD", "无法获取历史数据"));
                return;
            }

            double[] closes = extractCloses(history);
            double[] volumes = extractVolumes(history);
            double currentPrice = closes[closes.length - 1];

            // Compute indicators
            double[] sma20 = computeSMA(closes, 20);
            double[] sma50 = computeSMA(closes, 50);
            double[] rsi = computeRSI(closes, 14);
            double[] macdLine = computeEMA(closes, 12);
            double[] signalLine = computeEMA(macdLine, 26);
            double[] macdHistogram = new double[macdLine.length];
            for (int i = 0; i < macdLine.length; i++) {
                macdHistogram[i] = macdLine[i] - signalLine[i];
            }
            double[] bollingerUpper = new double[closes.length];
            double[] bollingerMiddle = new double[closes.length];
            double[] bollingerLower = new double[closes.length];
            computeBollingerBands(closes, 20, 2.0, bollingerUpper, bollingerMiddle, bollingerLower);

            // Get latest values
            double latestSMA20 = sma20[sma20.length - 1];
            double latestSMA50 = sma50[sma50.length - 1];
            double latestRSI = rsi[rsi.length - 1];
            double latestMACDHist = macdHistogram[macdHistogram.length - 1];
            double prevMACDHist = macdHistogram.length > 1 ? macdHistogram[macdHistogram.length - 2] : 0;
            double latestBollingerUpper = bollingerUpper[bollingerUpper.length - 1];
            double latestBollingerMiddle = bollingerMiddle[bollingerMiddle.length - 1];
            double latestBollingerLower = bollingerLower[bollingerLower.length - 1];

            // Volume trend
            double avgVolumeRecent = average(volumes, Math.max(0, volumes.length - 5));
            double avgVolumePrior = average(volumes, Math.max(0, volumes.length - 20));
            String volumeTrend = avgVolumeRecent > avgVolumePrior * 1.2 ? "放量" :
                                 avgVolumeRecent < avgVolumePrior * 0.8 ? "缩量" : "平稳";

            // 5-day price change
            double priceChange5d = closes.length > 5
                ? (currentPrice - closes[closes.length - 6]) / closes[closes.length - 6] * 100
                : 0.0;

            String userPrompt = """
                请分析 %s 的技术面数据:

                - 当前价格: %.2f
                - SMA(20): %.2f
                - SMA(50): %.2f
                - RSI(14): %.2f
                - MACD Histogram: %.4f (前一日: %.4f)
                - 布林带上轨: %.2f, 中轨: %.2f, 下轨: %.2f
                - 成交量趋势: %s (近5日均量: %.0f, 近20日均量: %.0f)
                - 5日涨跌幅: %.2f%%
                """.formatted(
                    ticker,
                    currentPrice,
                    latestSMA20,
                    latestSMA50,
                    latestRSI,
                    latestMACDHist,
                    prevMACDHist,
                    latestBollingerUpper,
                    latestBollingerMiddle,
                    latestBollingerLower,
                    volumeTrend,
                    avgVolumeRecent,
                    avgVolumePrior,
                    priceChange5d
                );

            String response = chatClient.prompt()
                .system(SYSTEM_PROMPT)
                .user(userPrompt)
                .call()
                .content();

            AnalysisResult result = parseResponse(response, ticker);
            state.addAnalysis(result);

        } catch (Exception e) {
            log.warn("Technical analysis failed for {}: {}", ticker, e.getMessage());
            state.addAnalysis(new AnalysisResult(name(), ticker, 5.0, "HOLD", "技术分析异常: " + e.getMessage()));
        }
    }

    private AnalysisResult parseResponse(String response, String ticker) {
        try {
            String json = extractJson(response);
            JsonNode root = objectMapper.readTree(json);

            double score = root.path("score").asDouble(5.0);
            String signal = root.path("signal").asText("HOLD");
            String reasoning = root.path("reasoning").asText("");

            score = Math.max(1.0, Math.min(10.0, score));
            signal = normalizeSignal(signal);

            return new AnalysisResult(name(), ticker, score, signal, reasoning);
        } catch (Exception e) {
            log.warn("Failed to parse technical LLM response for {}: {}", ticker, e.getMessage());
            return new AnalysisResult(name(), ticker, 5.0, "HOLD", "无法解析技术分析结果: " + e.getMessage());
        }
    }

    private String extractJson(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    private String normalizeSignal(String signal) {
        if (signal == null) return "HOLD";
        String upper = signal.toUpperCase().trim();
        if (upper.contains("BUY")) return "BUY";
        if (upper.contains("SELL")) return "SELL";
        return "HOLD";
    }

    // --- Technical Indicator Computations ---

    private double[] extractCloses(List<Map<String, Object>> history) {
        return history.stream()
            .mapToDouble(row -> {
                Object val = row.get("close");
                return val instanceof Number ? ((Number) val).doubleValue() : 0.0;
            })
            .toArray();
    }

    private double[] extractVolumes(List<Map<String, Object>> history) {
        return history.stream()
            .mapToDouble(row -> {
                Object val = row.get("volume");
                return val instanceof Number ? ((Number) val).doubleValue() : 0.0;
            })
            .toArray();
    }

    /**
     * Simple Moving Average
     */
    private double[] computeSMA(double[] data, int period) {
        double[] result = new double[data.length];
        double sum = 0;
        for (int i = 0; i < data.length; i++) {
            sum += data[i];
            if (i >= period) {
                sum -= data[i - period];
            }
            int count = Math.min(i + 1, period);
            result[i] = sum / count;
        }
        return result;
    }

    /**
     * Exponential Moving Average
     */
    private double[] computeEMA(double[] data, int period) {
        double[] result = new double[data.length];
        double multiplier = 2.0 / (period + 1);
        result[0] = data[0];
        for (int i = 1; i < data.length; i++) {
            result[i] = (data[i] - result[i - 1]) * multiplier + result[i - 1];
        }
        return result;
    }

    /**
     * RSI (Relative Strength Index)
     */
    private double[] computeRSI(double[] closes, int period) {
        double[] rsi = new double[closes.length];
        double[] gains = new double[closes.length];
        double[] losses = new double[closes.length];

        for (int i = 1; i < closes.length; i++) {
            double change = closes[i] - closes[i - 1];
            gains[i] = change > 0 ? change : 0;
            losses[i] = change < 0 ? -change : 0;
        }

        double avgGain = 0;
        double avgLoss = 0;

        // Initial SMA
        for (int i = 1; i <= period && i < closes.length; i++) {
            avgGain += gains[i];
            avgLoss += losses[i];
        }
        avgGain /= period;
        avgLoss /= period;

        rsi[period] = avgLoss == 0 ? 100 : 100 - (100 / (1 + avgGain / avgLoss));

        // Subsequent EMA-based RSI
        for (int i = period + 1; i < closes.length; i++) {
            avgGain = (avgGain * (period - 1) + gains[i]) / period;
            avgLoss = (avgLoss * (period - 1) + losses[i]) / period;
            rsi[i] = avgLoss == 0 ? 100 : 100 - (100 / (1 + avgGain / avgLoss));
        }

        return rsi;
    }

    /**
     * Bollinger Bands (20-period, 2 standard deviations)
     */
    private void computeBollingerBands(double[] closes, int period, double stdDevMultiplier,
                                        double[] upper, double[] middle, double[] lower) {
        double[] sma = computeSMA(closes, period);
        for (int i = 0; i < closes.length; i++) {
            middle[i] = sma[i];
            int start = Math.max(0, i - period + 1);
            int count = i - start + 1;
            double sumSqDiff = 0;
            for (int j = start; j <= i; j++) {
                double diff = closes[j] - sma[i];
                sumSqDiff += diff * diff;
            }
            double stdDev = Math.sqrt(sumSqDiff / count);
            upper[i] = sma[i] + stdDevMultiplier * stdDev;
            lower[i] = sma[i] - stdDevMultiplier * stdDev;
        }
    }

    private double average(double[] arr, int fromIndex) {
        if (arr.length == 0 || fromIndex >= arr.length) return 0;
        int start = Math.max(0, fromIndex);
        double sum = 0;
        int count = 0;
        for (int i = start; i < arr.length; i++) {
            sum += arr[i];
            count++;
        }
        return count > 0 ? sum / count : 0;
    }
}
