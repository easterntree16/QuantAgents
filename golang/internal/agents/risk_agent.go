package agents

import (
	"context"
	"encoding/json"
	"fmt"
	"math"
	"sort"

	openai "github.com/sashabaranov/go-openai"

	"github.com/multi-agent-trading/golang/internal/model"
	"github.com/multi-agent-trading/golang/internal/tools"
)

// RiskConfigParams holds risk management configuration
type RiskConfigParams struct {
	MaxPositionSize  float64
	MaxDrawdownLimit float64
	StopLossPct      float64
	TakeProfitPct    float64
	MaxPortfolioRisk float64
}

// RiskAgent implements dual-layer risk management
type RiskAgent struct {
	BaseLLMAgent
	MarketData *tools.MarketDataProvider
	RiskConfig RiskConfigParams
}

// NewRiskAgent creates a new RiskAgent
func NewRiskAgent(client *openai.Client, model string, marketData *tools.MarketDataProvider, cfg RiskConfigParams) *RiskAgent {
	return &RiskAgent{
		BaseLLMAgent: BaseLLMAgent{Client: client, Model: model},
		MarketData:   marketData,
		RiskConfig:   cfg,
	}
}

func (r *RiskAgent) Name() string { return "risk" }

// riskLLMResult represents the LLM's soft risk assessment
type riskLLMResult struct {
	Approved          bool     `json:"approved"`
	AdjustedPositionPct float64 `json:"adjusted_position_pct"`
	SoftWarnings      []string `json:"soft_warnings"`
	Reasoning         string   `json:"reasoning"`
}

// Assess performs dual-layer risk management: hard rules (deterministic) + soft rules (LLM)
func (r *RiskAgent) Assess(ctx context.Context, ticker string, debateResult *model.DebateResult, portfolioValue float64) (*model.RiskAssessment, error) {
	proposedPosition := debateResult.TargetPositionPct

	// Calculate VaR from historical data
	var95 := r.calculateVaR(ticker)

	// ===== Hard Rules (deterministic, no LLM) =====
	var violations []string

	// Rule 1: position size limit
	if proposedPosition > r.RiskConfig.MaxPositionSize {
		violations = append(violations, fmt.Sprintf(
			"仓位%.1f%%超限%.1f%%",
			proposedPosition*100,
			r.RiskConfig.MaxPositionSize*100,
		))
	}

	// Rule 2: VaR * position > max portfolio risk
	if var95*proposedPosition > r.RiskConfig.MaxPortfolioRisk {
		violations = append(violations, fmt.Sprintf(
			"VaR(%.4f) * 仓位(%.1f%%) = %.4f 超过组合风险上限%.4f",
			var95,
			proposedPosition*100,
			var95*proposedPosition,
			r.RiskConfig.MaxPortfolioRisk,
		))
	}

	// If ANY hard rule violated, return immediately
	if len(violations) > 0 {
		return &model.RiskAssessment{
			Approved:            false,
			RiskScore:           9.0,
			Var95:               var95,
			HardRuleViolations:  violations,
			AdjustedPositionPct: 0.0,
			Reasoning:           fmt.Sprintf("硬规则否决: %v", violations),
		}, nil
	}

	// ===== Soft Rules (LLM-based) =====
	systemPrompt := `你是一位严格的风控官。你已经看到了辩论结果和硬规则检查结果。
你的任务是做最终的风控判断。
即使硬规则都通过了，如果你认为存在未被量化的风险，你仍然可以建议降低仓位或否决交易。
你是最后一道防线。
请输出JSON:
{"approved": <true/false>, "adjusted_position_pct": <0-1>, "soft_warnings": ["警告1"], "reasoning": "<100字以内>"}`

	userPrompt := fmt.Sprintf(`请对以下交易决策做风控评估：
标的: %s
辩论结论: %s
建议仓位: %.2f%%
辩论置信度: %.2f%%
VaR(95%%): %.4f
辩论理由: %s`,
		ticker,
		debateResult.FinalSignal,
		proposedPosition*100,
		debateResult.Confidence*100,
		var95,
		debateResult.Reasoning,
	)

	content, err := r.CallLLMWithTemperature(ctx, systemPrompt, userPrompt, 0.1)
	if err != nil {
		// Conservative reject on LLM failure
		return &model.RiskAssessment{
			Approved:            false,
			RiskScore:           8.0,
			Var95:               var95,
			AdjustedPositionPct: 0.0,
			Reasoning:           fmt.Sprintf("风控LLM调用失败，保守否决: %s", err.Error()),
		}, nil
	}

	var llmResult riskLLMResult
	if err := json.Unmarshal(extractJSON(content), &llmResult); err != nil {
		return &model.RiskAssessment{
			Approved:            false,
			RiskScore:           8.0,
			Var95:               var95,
			AdjustedPositionPct: 0.0,
			Reasoning:           "风控LLM输出解析失败，保守否决",
		}, nil
	}

	// Cap adjusted position at MaxPositionSize
	adjustedPosition := llmResult.AdjustedPositionPct
	if adjustedPosition > r.RiskConfig.MaxPositionSize {
		adjustedPosition = r.RiskConfig.MaxPositionSize
	}

	// Get current price for stop-loss/take-profit calculation
	currentPrice, err := r.MarketData.GetCurrentPrice(ticker)
	if err != nil {
		currentPrice = 0
	}

	stopLoss := currentPrice * (1 - r.RiskConfig.StopLossPct)
	takeProfit := currentPrice * (1 + r.RiskConfig.TakeProfitPct)

	return &model.RiskAssessment{
		Approved:            llmResult.Approved,
		RiskScore:           computeRiskScore(llmResult.Approved, var95, adjustedPosition),
		Var95:               var95,
		SoftWarnings:        llmResult.SoftWarnings,
		AdjustedPositionPct: adjustedPosition,
		StopLoss:            stopLoss,
		TakeProfit:          takeProfit,
		Reasoning:           llmResult.Reasoning,
	}, nil
}

// calculateVaR computes 95% Value at Risk from historical daily returns
func (r *RiskAgent) calculateVaR(ticker string) float64 {
	bars, err := r.MarketData.GetHistory(ticker, "1y")
	if err != nil || len(bars) < 30 {
		return 0.05 // fallback default
	}

	// Compute daily returns
	returns := make([]float64, 0, len(bars)-1)
	for i := 1; i < len(bars); i++ {
		if bars[i-1].Close == 0 {
			continue
		}
		ret := (bars[i].Close - bars[i-1].Close) / bars[i-1].Close
		returns = append(returns, ret)
	}

	if len(returns) < 30 {
		return 0.05
	}

	// Sort returns ascending
	sort.Float64s(returns)

	// 5th percentile (VaR 95%)
	idx := int(float64(len(returns)) * 0.05)
	if idx >= len(returns) {
		idx = len(returns) - 1
	}
	var95 := math.Abs(returns[idx])

	if var95 == 0 {
		return 0.05
	}
	return var95
}

// computeRiskScore computes a risk score from 0-10
func computeRiskScore(approved bool, var95, positionPct float64) float64 {
	if !approved {
		return 9.0
	}
	score := (var95 * 100) + (positionPct * 50)
	if score > 10 {
		score = 10
	}
	return score
}
