package graph

import (
	"context"
	"fmt"
	"sync"

	"github.com/multi-agent-trading/golang/internal/agents"
	"github.com/multi-agent-trading/golang/internal/model"
)

/*
TradingOrchestrator - Go语言交易编排器

面试要点（重要！）：
  - goroutine + channel 实现 Fan-out/Fan-in，比 Python/Java 更轻量
  - sync.WaitGroup 确保所有并行Agent完成
  - channel 是 Go 的核心并发原语，类型安全、无需锁
  - 对比 Python LangGraph: Go 版更底层但性能更高
  - errgroup 可替代 WaitGroup 实现错误传播

架构：
  START → [goroutine: Fundamental + Technical + Sentiment] → channel Fan-in
  → Debate → Risk → Execute/Reject → END
*/
type TradingOrchestrator struct {
	AnalysisAgents []agents.Agent
	DebateAgent    *agents.DebateAgent
	RiskAgent      *agents.RiskAgent
	ExecutionAgent *agents.ExecutionAgent
}

func NewOrchestrator(
	analysisAgents []agents.Agent,
	debateAgent *agents.DebateAgent,
	riskAgent *agents.RiskAgent,
	executionAgent *agents.ExecutionAgent,
) *TradingOrchestrator {
	return &TradingOrchestrator{
		AnalysisAgents: analysisAgents,
		DebateAgent:    debateAgent,
		RiskAgent:      riskAgent,
		ExecutionAgent: executionAgent,
	}
}

// Execute 运行完整决策流程
func (o *TradingOrchestrator) Execute(ctx context.Context, ticker string, portfolioValue float64) (*model.TradingState, error) {
	state := &model.TradingState{
		Ticker:         ticker,
		PortfolioValue: portfolioValue,
	}

	// ===== Step 1: 并行 Fan-out =====
	// 每个Agent在独立的goroutine中执行，结果通过channel汇聚
	resultCh := make(chan *model.AnalysisResult, len(o.AnalysisAgents))
	errCh := make(chan error, len(o.AnalysisAgents))
	var wg sync.WaitGroup

	for _, agent := range o.AnalysisAgents {
		wg.Add(1)
		go func(a agents.Agent) {
			defer wg.Done()
			result, err := a.Analyze(ctx, ticker)
			if err != nil {
				errCh <- fmt.Errorf("[%s] %w", a.Name(), err)
				return
			}
			resultCh <- result
		}(agent)
	}

	// 等待所有goroutine完成后关闭channel
	go func() {
		wg.Wait()
		close(resultCh)
		close(errCh)
	}()

	// ===== Step 2: Fan-in 收集结果 =====
	for result := range resultCh {
		state.Analyses = append(state.Analyses, *result)
	}

	// 检查是否有错误
	for err := range errCh {
		fmt.Printf("警告: %v\n", err)
	}

	if len(state.Analyses) == 0 {
		return state, fmt.Errorf("所有分析Agent都失败了")
	}

	// ===== Step 3: 辩论 =====
	debateResult, err := o.DebateAgent.Debate(ctx, state.Analyses)
	if err != nil {
		return state, fmt.Errorf("辩论Agent失败: %w", err)
	}
	state.DebateResult = debateResult

	// ===== Step 4: 风控检查 =====
	riskAssessment, err := o.RiskAgent.Assess(ctx, ticker, state.DebateResult, portfolioValue)
	if err != nil {
		return state, fmt.Errorf("风控Agent失败: %w", err)
	}
	state.RiskAssessment = riskAssessment

	// ===== Step 5: 执行 =====
	execResult, err := o.ExecutionAgent.Execute(ctx, ticker, state.DebateResult, state.RiskAssessment, portfolioValue)
	if err != nil {
		return state, fmt.Errorf("执行Agent失败: %w", err)
	}
	state.ExecutionResult = execResult

	return state, nil
}
