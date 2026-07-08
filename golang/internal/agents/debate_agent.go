package agents

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"

	openai "github.com/sashabaranov/go-openai"

	"github.com/multi-agent-trading/golang/internal/model"
)

const maxDebateRounds = 2

// DebateAgent implements multi-round Bull/Bear debate with Judge
type DebateAgent struct {
	BaseLLMAgent
}

// NewDebateAgent creates a new DebateAgent
func NewDebateAgent(client *openai.Client, model string) *DebateAgent {
	return &DebateAgent{
		BaseLLMAgent: BaseLLMAgent{Client: client, Model: model},
	}
}

func (d *DebateAgent) Name() string { return "debate" }

// bullResult represents the Bull side's output
type bullResult struct {
	Arguments  []string `json:"arguments"`
	Confidence float64  `json:"confidence"`
}

// bearResult represents the Bear side's output
type bearResult struct {
	Arguments  []string `json:"arguments"`
	Confidence float64  `json:"confidence"`
}

// judgeResult represents the Judge's verdict
type judgeResult struct {
	FinalSignal       string  `json:"final_signal"`
	Confidence        float64  `json:"confidence"`
	Reasoning         string  `json:"reasoning"`
	RecommendedAction string  `json:"recommended_action"`
	TargetPositionPct float64 `json:"target_position_pct"`
}

// Debate runs a multi-round Bull/Bear debate and returns the Judge's verdict
func (d *DebateAgent) Debate(ctx context.Context, analyses []model.AnalysisResult) (*model.DebateResult, error) {
	summary := formatAnalysesSummary(analyses)

	bullSys := `你是一位坚定的看多分析师(Bull)。你的任务是基于以下分析数据，尽全力为"买入"找理由。
即使数据不完美，也要挖掘正面因素。但不要编造数据。
请输出JSON:
{"arguments": ["论点1", "论点2", "论点3"], "confidence": <0-1的看多信心>}`

	bearSys := `你是一位谨慎的看空分析师(Bear)。你的任务是基于以下分析数据，尽全力为"卖出/不买"找理由。
找出风险点和被忽视的负面因素。但不要编造数据。
请输出JSON:
{"arguments": ["论点1", "论点2", "论点3"], "confidence": <0-1的看空信心>}`

	judgeSys := `你是一位中立的投资决策裁判。你刚刚听完了Bull方和Bear方的辩论。
基于双方论点和原始分析数据，做出最终裁决。
请输出JSON:
{"final_signal": "<BUY/SELL/HOLD>", "confidence": <0-1>, "reasoning": "<200字以内>", "recommended_action": "<具体建议>", "target_position_pct": <0-1>}`

	// Round 1: Bull argues
	bullUser := fmt.Sprintf("分析数据:\n%s\n请给出你的看多论点。", summary)
	bullResp, err := d.CallLLMWithTemperature(ctx, bullSys, bullUser, 0.5)
	if err != nil {
		return d.fallbackDebateResult(analyses), nil
	}
	bull := parseBullResult(bullResp)

	// Round 1: Bear rebuts Bull
	bearUser := fmt.Sprintf("分析数据:\n%s\nBull方刚才的论点: %s\n请反驳并强化你的看空立场。",
		summary, formatArguments(bull.Arguments))
	bearResp, err := d.CallLLMWithTemperature(ctx, bearSys, bearUser, 0.5)
	if err != nil {
		return d.fallbackDebateResult(analyses), nil
	}
	bear := parseBearResult(bearResp)

	// Round 2: Bull rebuts Bear
	bullUser2 := fmt.Sprintf("分析数据:\n%s\nBear方刚才的论点: %s\n请反驳并强化你的看多立场。",
		summary, formatArguments(bear.Arguments))
	bullResp2, err := d.CallLLMWithTemperature(ctx, bullSys, bullUser2, 0.5)
	if err == nil {
		bull2 := parseBullResult(bullResp2)
		bull.Arguments = append(bull.Arguments, bull2.Arguments...)
	}

	// Round 2: Bear rebuts Bull
	bearUser2 := fmt.Sprintf("分析数据:\n%s\nBull方刚才的论点: %s\n请反驳并强化你的看空立场。",
		summary, formatArguments(bull.Arguments))
	bearResp2, err := d.CallLLMWithTemperature(ctx, bearSys, bearUser2, 0.5)
	if err == nil {
		bear2 := parseBearResult(bearResp2)
		bear.Arguments = append(bear.Arguments, bear2.Arguments...)
	}

	// Judge renders verdict
	judgeUser := fmt.Sprintf("Bull方论点: %s\nBear方论点: %s\n基于双方论点和原始分析数据，做出最终裁决。",
		formatArguments(bull.Arguments), formatArguments(bear.Arguments))
	judgeResp, err := d.CallLLMWithTemperature(ctx, judgeSys, judgeUser, 0.3)
	if err != nil {
		return d.fallbackDebateResult(analyses), nil
	}
	judge := parseJudgeResult(judgeResp)

	return &model.DebateResult{
		BullArguments:     bull.Arguments,
		BearArguments:     bear.Arguments,
		FinalSignal:       judge.FinalSignal,
		Confidence:        judge.Confidence,
		Reasoning:         judge.Reasoning,
		RecommendedAction: judge.RecommendedAction,
		TargetPositionPct: judge.TargetPositionPct,
	}, nil
}

// formatAnalysesSummary formats all analysis results into a summary string
func formatAnalysesSummary(analyses []model.AnalysisResult) string {
	var sb strings.Builder
	for _, a := range analyses {
		sb.WriteString(fmt.Sprintf("[%s] 评分: %.1f/10 | 信号: %s | 理由: %s\n",
			a.Agent, a.Score, a.Signal, a.Reasoning))
	}
	return sb.String()
}

// formatArguments formats a list of arguments into a readable string
func formatArguments(args []string) string {
	if len(args) == 0 {
		return "无论点"
	}
	var sb strings.Builder
	for i, arg := range args {
		sb.WriteString(fmt.Sprintf("%d. %s\n", i+1, arg))
	}
	return sb.String()
}

// parseBullResult parses the Bull's LLM response
func parseBullResult(content string) bullResult {
	var result bullResult
	if err := json.Unmarshal(extractJSON(content), &result); err != nil {
		return bullResult{
			Arguments:  []string{"数据整体偏正面"},
			Confidence: 0.5,
		}
	}
	return result
}

// parseBearResult parses the Bear's LLM response
func parseBearResult(content string) bearResult {
	var result bearResult
	if err := json.Unmarshal(extractJSON(content), &result); err != nil {
		return bearResult{
			Arguments:  []string{"存在潜在风险"},
			Confidence: 0.5,
		}
	}
	return result
}

// parseJudgeResult parses the Judge's LLM response
func parseJudgeResult(content string) judgeResult {
	var result judgeResult
	if err := json.Unmarshal(extractJSON(content), &result); err != nil {
		return judgeResult{
			FinalSignal: "HOLD",
			Confidence:  0.3,
			Reasoning:   "辩论结果解析失败，保守持有",
		}
	}
	return result
}

// extractJSON extracts JSON from LLM response that may contain markdown code fences
func extractJSON(content string) []byte {
	s := strings.TrimSpace(content)
	// Strip markdown code fences: ```json ... ``` or ``` ... ```
	if strings.HasPrefix(s, "```") {
		if idx := strings.Index(s, "\n"); idx != -1 {
			s = s[idx+1:]
		}
		if idx := strings.LastIndex(s, "```"); idx != -1 {
			s = s[:idx]
		}
		s = strings.TrimSpace(s)
	}
	if b := []byte(s); len(b) > 0 {
		return b
	}
	return []byte("{}")
}

// fallbackDebateResult returns a safe default when debate fails
func (d *DebateAgent) fallbackDebateResult(analyses []model.AnalysisResult) *model.DebateResult {
	var bullArgs, bearArgs []string
	for _, a := range analyses {
		switch a.Signal {
		case "BUY":
			bullArgs = append(bullArgs, fmt.Sprintf("[%s] %s (评分%.1f)", a.Agent, a.Reasoning, a.Score))
		case "SELL":
			bearArgs = append(bearArgs, fmt.Sprintf("[%s] %s (评分%.1f)", a.Agent, a.Reasoning, a.Score))
		}
	}
	return &model.DebateResult{
		BullArguments:     bullArgs,
		BearArguments:     bearArgs,
		FinalSignal:       "HOLD",
		Confidence:        0.3,
		Reasoning:         "辩论过程出错，保守持有",
		TargetPositionPct: 0.0,
	}
}

// NewDebateAgentFromBase creates a DebateAgent from an existing BaseLLMAgent
func NewDebateAgentFromBase(base BaseLLMAgent) *DebateAgent {
	return &DebateAgent{BaseLLMAgent: base}
}
