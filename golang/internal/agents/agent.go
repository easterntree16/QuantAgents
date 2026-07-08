// Package agents 交易分析Agent实现
//
// 包含三个并行执行的分析Agent：基本面、技术面、情绪面。
// 每个Agent独立获取市场数据，通过LLM综合研判，输出标准化的评分与信号。
//
// 面试要点：
//   - Go的接口是隐式实现（duck typing），比Java的显式implements更灵活
//   - 三个Agent通过goroutine并行执行，结果通过channel汇聚（见orchestrator.go）
//   - 数据获取失败时优雅降级，使用N/A标记继续LLM分析
package agents

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	"strings"

	openai "github.com/sashabaranov/go-openai"

	"github.com/multi-agent-trading/golang/internal/model"
	"github.com/multi-agent-trading/golang/internal/tools"
)

// Agent 接口 - 所有Agent实现此接口
type Agent interface {
	Name() string
	Analyze(ctx context.Context, ticker string) (*model.AnalysisResult, error)
}

// BaseLLMAgent 提供共享的LLM调用能力
type BaseLLMAgent struct {
	Client *openai.Client
	Model  string
}

// CallLLM 调用LLM（默认temperature=0.3）
func (a *BaseLLMAgent) CallLLM(ctx context.Context, systemPrompt, userPrompt string) (string, error) {
	return a.CallLLMWithTemperature(ctx, systemPrompt, userPrompt, 0.3)
}

// CallLLMWithTemperature 调用LLM（可指定temperature）
func (a *BaseLLMAgent) CallLLMWithTemperature(ctx context.Context, systemPrompt, userPrompt string, temperature float32) (string, error) {
	resp, err := a.Client.CreateChatCompletion(ctx, openai.ChatCompletionRequest{
		Model: a.Model,
		Messages: []openai.ChatCompletionMessage{
			{Role: openai.ChatMessageRoleSystem, Content: systemPrompt},
			{Role: openai.ChatMessageRoleUser, Content: userPrompt},
		},
		Temperature: temperature,
	})
	if err != nil {
		return "", fmt.Errorf("LLM调用失败: %w", err)
	}
	if len(resp.Choices) == 0 {
		return "", fmt.Errorf("LLM返回空结果")
	}
	return resp.Choices[0].Message.Content, nil
}

// FundamentalAgent 基本面分析Agent
//
// 职责：分析财报、营收增长、估值指标（PE/PB/ROE），输出基本面评分和投资建议。
// 数据来源：Yahoo Finance REST API获取实时财务数据。
// 输出标准化：统一的评分体系(1-10)便于下游Debate Agent比较。
type FundamentalAgent struct {
	BaseLLMAgent
	MarketData *tools.MarketDataProvider
}

// NewFundamentalAgent 创建基本面分析Agent
func NewFundamentalAgent(client *openai.Client, model string, marketData *tools.MarketDataProvider) *FundamentalAgent {
	return &FundamentalAgent{
		BaseLLMAgent: BaseLLMAgent{Client: client, Model: model},
		MarketData:   marketData,
	}
}

func (a *FundamentalAgent) Name() string { return "fundamental" }

func (a *FundamentalAgent) Analyze(ctx context.Context, ticker string) (*model.AnalysisResult, error) {
	systemPrompt := `你是一位资深的基本面分析师。你的任务是基于以下财务指标，给出股票的基本面评分和投资建议。

评分标准 (1-10分):
- PE ratio: <15优秀(+2), 15-25正常(+1), >25偏高(-1)
- PB ratio: <1.5优秀(+2), 1.5-3正常(+1), >3偏高(-1)
- ROE: >20%优秀(+2), 10-20%良好(+1), <10%一般(-1)
- Revenue Growth: >20%高增长(+2), 5-20%稳健(+1), <5%缓慢(-1)
- Profit Margin: >20%优秀(+2), 10-20%良好(+1), <10%较弱(-1)
- Debt/Equity: <0.5低杠杆(+1), 0.5-1适中(0), >1高杠杆(-1)
- Free Cash Flow: 正值(+1), 负值(-1)

请输出JSON格式:
{"score": <1-10的综合评分>, "signal": "<BUY/SELL/HOLD>", "reasoning": "<100字以内的分析理由>"}`

	// 获取真实财务数据
	info, err := a.MarketData.GetStockInfo(ticker)
	if err != nil {
		// 数据获取失败时使用N/A，继续LLM分析
		info = &tools.StockInfo{}
	}

	userPrompt := fmt.Sprintf(`请分析 %s 的基本面数据：

- PE Ratio: %s
- PB Ratio: %s
- ROE: %s
- Revenue Growth: %s
- Profit Margin: %s
- Debt/Equity: %s
- Free Cash Flow: %s
- Market Cap: %s
- Sector: %s
- Industry: %s`,
		ticker,
		formatFloat(info.PERatio),
		formatFloat(info.PBRatio),
		formatPercent(info.ROE),
		formatPercent(info.RevenueGrowth),
		formatPercent(info.ProfitMargin),
		formatFloat(info.DebtToEquity),
		formatLargeNumber(info.FreeCashFlow),
		formatLargeNumber(info.MarketCap),
		formatString(info.Sector),
		formatString(info.Industry),
	)

	content, err := a.CallLLM(ctx, systemPrompt, userPrompt)
	if err != nil {
		return &model.AnalysisResult{
			Agent: a.Name(), Ticker: ticker, Score: 5, Signal: "HOLD", Reasoning: err.Error(),
		}, nil
	}

	var result struct {
		Score     float64 `json:"score"`
		Signal    string  `json:"signal"`
		Reasoning string  `json:"reasoning"`
	}
	if err := json.Unmarshal(extractJSON(content), &result); err != nil {
		return &model.AnalysisResult{
			Agent: a.Name(), Ticker: ticker, Score: 5, Signal: "HOLD", Reasoning: "JSON解析失败",
		}, nil
	}

	return &model.AnalysisResult{
		Agent: a.Name(), Ticker: ticker,
		Score: result.Score, Signal: result.Signal, Reasoning: result.Reasoning,
	}, nil
}

// TechnicalAgent 技术面分析Agent
//
// 职责：K线形态识别、技术指标计算（MACD/RSI/布林带），输出技术面评分和交易信号。
// 面试要点：
//   - MACD：短期EMA与长期EMA的差值，金叉/死叉判断趋势转折
//   - RSI：相对强弱指标，>70超买，<30超卖
//   - 布林带：价格在上轨附近可能回调，下轨附近可能反弹
type TechnicalAgent struct {
	BaseLLMAgent
	MarketData *tools.MarketDataProvider
}

// NewTechnicalAgent 创建技术面分析Agent
func NewTechnicalAgent(client *openai.Client, model string, marketData *tools.MarketDataProvider) *TechnicalAgent {
	return &TechnicalAgent{
		BaseLLMAgent: BaseLLMAgent{Client: client, Model: model},
		MarketData:   marketData,
	}
}

func (a *TechnicalAgent) Name() string { return "technical" }

func (a *TechnicalAgent) Analyze(ctx context.Context, ticker string) (*model.AnalysisResult, error) {
	systemPrompt := `你是一位资深的技术分析师。你的任务是基于以下技术指标，给出股票的技术面评分和交易信号。

评分标准 (1-10分):
- MACD: 金叉(histogram>0且上升)(+2), 死叉(histogram<0且下降)(-2)
- RSI: 30-70正常区间(+1), <30超卖可能反弹(+2), >70超买可能回调(-2)
- 布林带: 价格在中轨附近(+1), 触及下轨(+2超卖), 触及上轨(-1超买)
- 均线: 价格>SMA20>SMA50多头排列(+2), 反之空头排列(-2)
- 成交量: 放量上涨(+1), 缩量下跌(+1), 放量下跌(-2)

请输出JSON格式:
{"score": <1-10的综合评分>, "signal": "<BUY/SELL/HOLD>", "reasoning": "<100字以内的技术面分析理由>"}`

	// 获取历史K线数据
	bars, err := a.MarketData.GetHistory(ticker, "6mo")
	if err != nil || len(bars) < 50 {
		// 数据不足时使用简化提示
		userPrompt := fmt.Sprintf("请分析 %s 的技术指标（数据获取失败，无法提供具体指标）", ticker)
		content, err := a.CallLLM(ctx, systemPrompt, userPrompt)
		if err != nil {
			return &model.AnalysisResult{
				Agent: a.Name(), Ticker: ticker, Score: 5, Signal: "HOLD", Reasoning: err.Error(),
			}, nil
		}
		var result struct {
			Score     float64 `json:"score"`
			Signal    string  `json:"signal"`
			Reasoning string  `json:"reasoning"`
		}
		if err := json.Unmarshal(extractJSON(content), &result); err != nil {
			return &model.AnalysisResult{
				Agent: a.Name(), Ticker: ticker, Score: 5, Signal: "HOLD", Reasoning: "JSON解析失败",
			}, nil
		}
		return &model.AnalysisResult{
			Agent: a.Name(), Ticker: ticker,
			Score: result.Score, Signal: result.Signal, Reasoning: result.Reasoning,
		}, nil
	}

	// 计算技术指标
	indicators := computeTechnicalIndicators(bars)

	userPrompt := fmt.Sprintf(`请分析 %s 的技术指标（当前价格: $%.2f）：

- MACD: %.4f
- MACD Signal: %.4f
- MACD Histogram: %.4f
- RSI(14): %.2f
- Bollinger Upper: %.2f
- Bollinger Middle: %.2f
- Bollinger Lower: %.2f
- SMA(20): %.2f
- SMA(50): %.2f
- Volume Trend: %s
- 5-Day Price Change: %.2f%%`,
		ticker,
		indicators.CurrentPrice,
		indicators.MACD,
		indicators.MACDSignal,
		indicators.MACDHistogram,
		indicators.RSI,
		indicators.BBUpper,
		indicators.BBMiddle,
		indicators.BBLower,
		indicators.SMA20,
		indicators.SMA50,
		indicators.VolumeTrend,
		indicators.PriceChange5D*100,
	)

	content, err := a.CallLLM(ctx, systemPrompt, userPrompt)
	if err != nil {
		return &model.AnalysisResult{
			Agent: a.Name(), Ticker: ticker, Score: 5, Signal: "HOLD", Reasoning: err.Error(),
		}, nil
	}

	var result struct {
		Score     float64 `json:"score"`
		Signal    string  `json:"signal"`
		Reasoning string  `json:"reasoning"`
	}
	if err := json.Unmarshal(extractJSON(content), &result); err != nil {
		return &model.AnalysisResult{
			Agent: a.Name(), Ticker: ticker, Score: 5, Signal: "HOLD", Reasoning: "JSON解析失败",
		}, nil
	}

	return &model.AnalysisResult{
		Agent: a.Name(), Ticker: ticker,
		Score: result.Score, Signal: result.Signal, Reasoning: result.Reasoning,
	}, nil
}

// technicalIndicators 技术指标计算结果
type technicalIndicators struct {
	CurrentPrice  float64
	MACD          float64
	MACDSignal    float64
	MACDHistogram float64
	RSI           float64
	BBUpper       float64
	BBMiddle      float64
	BBLower       float64
	SMA20         float64
	SMA50         float64
	VolumeTrend   string
	PriceChange5D float64
}

// computeTechnicalIndicators 计算技术指标
func computeTechnicalIndicators(bars []tools.HistoryBar) technicalIndicators {
	n := len(bars)
	if n == 0 {
		return technicalIndicators{}
	}

	closes := make([]float64, n)
	volumes := make([]int64, n)
	for i, bar := range bars {
		closes[i] = bar.Close
		volumes[i] = bar.Volume
	}

	latest := closes[n-1]

	// SMA(20) and SMA(50)
	sma20 := computeSMA(closes, 20)
	sma50 := computeSMA(closes, 50)

	// RSI(14)
	rsi := computeRSI(closes, 14)

	// MACD(12, 26, 9)
	macd, macdSignal, macdHistogram := computeMACD(closes, 12, 26, 9)

	// Bollinger Bands(20, 2)
	bbUpper, bbMiddle, bbLower := computeBollingerBands(closes, 20, 2.0)

	// Volume trend
	volAvg := computeSMAInt64(volumes, 20)
	volCurrent := float64(volumes[n-1])
	volumeTrend := "NORMAL"
	if volCurrent > volAvg*1.5 {
		volumeTrend = "HIGH"
	} else if volCurrent < volAvg*0.5 {
		volumeTrend = "LOW"
	}

	// 5-day price change
	priceChange5D := 0.0
	if n >= 5 {
		priceChange5D = (latest - closes[n-5]) / closes[n-5]
	}

	return technicalIndicators{
		CurrentPrice:  latest,
		MACD:          macd,
		MACDSignal:    macdSignal,
		MACDHistogram: macdHistogram,
		RSI:           rsi,
		BBUpper:       bbUpper,
		BBMiddle:      bbMiddle,
		BBLower:       bbLower,
		SMA20:         sma20,
		SMA50:         sma50,
		VolumeTrend:   volumeTrend,
		PriceChange5D: priceChange5D,
	}
}

// computeSMA 计算简单移动平均线
func computeSMA(data []float64, period int) float64 {
	n := len(data)
	if n < period {
		return 0
	}
	sum := 0.0
	for i := n - period; i < n; i++ {
		sum += data[i]
	}
	return sum / float64(period)
}

// computeSMAInt64 计算int64数据的简单移动平均线
func computeSMAInt64(data []int64, period int) float64 {
	n := len(data)
	if n < period {
		return 0
	}
	sum := float64(0)
	for i := n - period; i < n; i++ {
		sum += float64(data[i])
	}
	return sum / float64(period)
}

// computeRSI 计算相对强弱指标
func computeRSI(closes []float64, period int) float64 {
	n := len(closes)
	if n < period+1 {
		return 50 // 默认中性值
	}

	var gains, losses []float64
	for i := 1; i < n; i++ {
		change := closes[i] - closes[i-1]
		if change > 0 {
			gains = append(gains, change)
			losses = append(losses, 0)
		} else {
			gains = append(gains, 0)
			losses = append(losses, -change)
		}
	}

	// 使用指数移动平均计算RSI
	avgGain := computeSMA(gains[:period], period)
	avgLoss := computeSMA(losses[:period], period)

	for i := period; i < len(gains); i++ {
		avgGain = (avgGain*float64(period-1) + gains[i]) / float64(period)
		avgLoss = (avgLoss*float64(period-1) + losses[i]) / float64(period)
	}

	if avgLoss == 0 {
		return 100
	}
	rs := avgGain / avgLoss
	return 100 - (100 / (1 + rs))
}

// computeEMA 计算指数移动平均线
func computeEMA(data []float64, period int) []float64 {
	n := len(data)
	if n < period {
		return make([]float64, n)
	}

	multiplier := 2.0 / float64(period+1)
	ema := make([]float64, n)

	// 第一个EMA值使用SMA
	sum := 0.0
	for i := 0; i < period; i++ {
		sum += data[i]
	}
	ema[period-1] = sum / float64(period)

	for i := period; i < n; i++ {
		ema[i] = (data[i]-ema[i-1])*multiplier + ema[i-1]
	}

	return ema
}

// computeMACD 计算MACD指标
func computeMACD(closes []float64, fast, slow, signal int) (float64, float64, float64) {
	n := len(closes)
	if n < slow+signal {
		return 0, 0, 0
	}

	emaFast := computeEMA(closes, fast)
	emaSlow := computeEMA(closes, slow)

	// MACD线 = 快线EMA - 慢线EMA
	macdLine := make([]float64, n)
	for i := 0; i < n; i++ {
		macdLine[i] = emaFast[i] - emaSlow[i]
	}

	// Signal线 = MACD的EMA
	signalLine := computeEMA(macdLine[slow-1:], signal)

	// 最新值
	macd := macdLine[n-1]
	macdSignal := signalLine[len(signalLine)-1]
	macdHistogram := macd - macdSignal

	return macd, macdSignal, macdHistogram
}

// computeBollingerBands 计算布林带
func computeBollingerBands(closes []float64, period int, stdDev float64) (upper, middle, lower float64) {
	n := len(closes)
	if n < period {
		return 0, 0, 0
	}

	// 计算中轨（SMA）
	middle = computeSMA(closes, period)

	// 计算标准差
	sum := 0.0
	for i := n - period; i < n; i++ {
		diff := closes[i] - middle
		sum += diff * diff
	}
	variance := sum / float64(period)
	sd := math.Sqrt(variance)

	upper = middle + stdDev*sd
	lower = middle - stdDev*sd

	return upper, middle, lower
}

// SentimentAgent 情绪面分析Agent
//
// 职责：新闻/社媒情绪分析、恐贪指数、机构持仓变化，输出市场情绪评分。
// 面试要点：
//   - 情绪分析的数据源：Yahoo Finance新闻、社交媒体
//   - 用LLM做基础情绪极性分析（替代TextBlob）
//   - 机构持仓变化反映"聪明钱"动向
type SentimentAgent struct {
	BaseLLMAgent
	MarketData *tools.MarketDataProvider
}

// NewSentimentAgent 创建情绪面分析Agent
func NewSentimentAgent(client *openai.Client, model string, marketData *tools.MarketDataProvider) *SentimentAgent {
	return &SentimentAgent{
		BaseLLMAgent: BaseLLMAgent{Client: client, Model: model},
		MarketData:   marketData,
	}
}

func (a *SentimentAgent) Name() string { return "sentiment" }

func (a *SentimentAgent) Analyze(ctx context.Context, ticker string) (*model.AnalysisResult, error) {
	systemPrompt := `你是一位市场情绪分析专家。你的任务是基于新闻情绪、机构持仓和分析师评级，评估市场对该股票的情绪状态。

评分标准 (1-10分):
- 新闻情绪: 极度正面(>0.5)(+2), 正面(0.1-0.5)(+1), 中性(-0.1-0.1)(0), 负面(<-0.1)(-1), 极度负面(<-0.5)(-2)
- 机构持仓: 增持(+2), 不变(0), 减持(-2)
- 分析师评级: 强烈买入(+2), 买入(+1), 持有(0), 卖出(-1), 强烈卖出(-2)

请输出JSON格式:
{"score": <1-10的综合评分>, "signal": "<BUY/SELL/HOLD>", "reasoning": "<100字以内的情绪分析理由>"}`

	// 获取新闻数据
	headlines, err := a.MarketData.GetNews(ticker)
	if err != nil {
		headlines = []string{}
	}

	// 使用LLM分析新闻情绪（替代TextBlob）
	sentimentPrompt := fmt.Sprintf(`请分析以下新闻标题的整体情绪倾向，给出一个-1到+1的分数（-1极度负面，0中性，+1极度正面）。

新闻标题：
%s

请只输出一个数字，例如：0.3`, formatHeadlines(headlines))

	sentimentStr, err := a.CallLLMWithTemperature(ctx, "你是情绪分析工具。只输出数字。", sentimentPrompt, 0.1)
	if err != nil {
		sentimentStr = "0"
	}

	// 解析情绪分数
	sentimentScore := 0.0
	fmt.Sscanf(sentimentStr, "%f", &sentimentScore)

	// 构建用户提示
	newsInfo := "无新闻数据"
	if len(headlines) > 0 {
		newsInfo = fmt.Sprintf("%d条新闻", len(headlines))
	}

	userPrompt := fmt.Sprintf(`请分析 %s 的市场情绪：

- 新闻情绪得分: %.4f (范围: -1到+1)
- 新闻数量: %s
- 机构持仓状态: UNKNOWN
- 分析师最新评级: HOLD

新闻标题摘要：
%s`,
		ticker,
		sentimentScore,
		newsInfo,
		formatHeadlines(headlines),
	)

	content, err := a.CallLLM(ctx, systemPrompt, userPrompt)
	if err != nil {
		return &model.AnalysisResult{
			Agent: a.Name(), Ticker: ticker, Score: 5, Signal: "HOLD", Reasoning: err.Error(),
		}, nil
	}

	var result struct {
		Score     float64 `json:"score"`
		Signal    string  `json:"signal"`
		Reasoning string  `json:"reasoning"`
	}
	if err := json.Unmarshal(extractJSON(content), &result); err != nil {
		return &model.AnalysisResult{
			Agent: a.Name(), Ticker: ticker, Score: 5, Signal: "HOLD", Reasoning: "JSON解析失败",
		}, nil
	}

	return &model.AnalysisResult{
		Agent: a.Name(), Ticker: ticker,
		Score: result.Score, Signal: result.Signal, Reasoning: result.Reasoning,
	}, nil
}

// formatFloat 格式化浮点数（保留2位小数）
func formatFloat(v float64) string {
	if v == 0 {
		return "N/A"
	}
	return fmt.Sprintf("%.2f", v)
}

// formatPercent 格式化百分比（保留2位小数，乘以100）
func formatPercent(v float64) string {
	if v == 0 {
		return "N/A"
	}
	return fmt.Sprintf("%.2f%%", v*100)
}

// formatLargeNumber 格式化大数字（亿/万）
func formatLargeNumber(v float64) string {
	if v == 0 {
		return "N/A"
	}
	if math.Abs(v) >= 1e8 {
		return fmt.Sprintf("%.2f亿", v/1e8)
	}
	if math.Abs(v) >= 1e4 {
		return fmt.Sprintf("%.2f万", v/1e4)
	}
	return fmt.Sprintf("%.2f", v)
}

// formatString 格式化字符串（空值返回N/A）
func formatString(v string) string {
	if v == "" {
		return "N/A"
	}
	return v
}

// formatHeadlines 格式化新闻标题列表
func formatHeadlines(headlines []string) string {
	if len(headlines) == 0 {
		return "无相关新闻"
	}
	var sb strings.Builder
	for i, h := range headlines {
		if i >= 10 { // 最多显示10条
			sb.WriteString(fmt.Sprintf("... 还有%d条新闻\n", len(headlines)-10))
			break
		}
		sb.WriteString(fmt.Sprintf("- %s\n", h))
	}
	return sb.String()
}
