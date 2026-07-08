package agents

import (
	"context"
	"fmt"
	"math"

	"github.com/google/uuid"

	"github.com/multi-agent-trading/golang/internal/model"
	"github.com/multi-agent-trading/golang/internal/tools"
)

// ExecutionAgent handles trade execution (dry-run mode)
type ExecutionAgent struct {
	MarketData *tools.MarketDataProvider
}

// NewExecutionAgent creates a new ExecutionAgent
func NewExecutionAgent(marketData *tools.MarketDataProvider) *ExecutionAgent {
	return &ExecutionAgent{
		MarketData: marketData,
	}
}

func (e *ExecutionAgent) Name() string { return "execution" }

// Execute runs the trade execution logic (no LLM, deterministic)
func (e *ExecutionAgent) Execute(ctx context.Context, ticker string, debateResult *model.DebateResult, riskAssessment *model.RiskAssessment, portfolioValue float64) (*model.ExecutionResult, error) {
	// Step 1: Risk check
	if !riskAssessment.Approved {
		return &model.ExecutionResult{
			Ticker:  ticker,
			Status:  "RISK_REJECTED",
			Message: fmt.Sprintf("风控否决: %s", riskAssessment.Reasoning),
		}, nil
	}

	// Step 2: HOLD check
	if debateResult.FinalSignal == "HOLD" {
		return &model.ExecutionResult{
			Ticker:  ticker,
			Side:    "HOLD",
			Status:  "NO_ACTION",
			Message: "辩论结论为HOLD，不执行交易",
		}, nil
	}

	// Step 3: Get current price
	currentPrice, err := e.MarketData.GetCurrentPrice(ticker)
	if err != nil {
		return &model.ExecutionResult{
			Ticker:  ticker,
			Status:  "ERROR",
			Message: fmt.Sprintf("获取当前价格失败: %s", err.Error()),
		}, nil
	}

	if currentPrice == 0 {
		return &model.ExecutionResult{
			Ticker:  ticker,
			Status:  "ERROR",
			Message: "当前价格为0，无法执行",
		}, nil
	}

	// Step 4: Compute quantity
	quantity := int(math.Floor(portfolioValue * riskAssessment.AdjustedPositionPct / currentPrice))
	if quantity <= 0 {
		return &model.ExecutionResult{
			Ticker:  ticker,
			Side:    debateResult.FinalSignal,
			Status:  "NO_ACTION",
			Message: "计算出的数量为0，不执行交易",
		}, nil
	}

	// Step 5: Compute limit price
	var limitPrice float64
	side := debateResult.FinalSignal
	switch side {
	case "BUY":
		limitPrice = currentPrice * 1.002
	case "SELL":
		limitPrice = currentPrice * 0.998
	default:
		limitPrice = currentPrice
	}

	// Step 6: Generate order ID
	orderID := fmt.Sprintf("MAT-%s", uuid.New().String()[:8])

	// Step 7: Dry run fill simulation
	var filledPrice float64
	switch side {
	case "BUY":
		filledPrice = currentPrice * 1.001
	case "SELL":
		filledPrice = currentPrice * 0.999
	default:
		filledPrice = currentPrice
	}

	// Step 8: Compute slippage
	slippage := math.Abs(filledPrice-limitPrice) / limitPrice

	return &model.ExecutionResult{
		OrderID:     orderID,
		Ticker:      ticker,
		Side:        side,
		Quantity:    quantity,
		Status:      "FILLED_DRY_RUN",
		FilledPrice: filledPrice,
		Slippage:    slippage,
		Message: fmt.Sprintf("[模拟] %s %s %d股 @ $%.2f (滑点: %.4f%%)",
			side, ticker, quantity, filledPrice, slippage*100),
	}, nil
}
