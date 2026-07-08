# Go 实现 — Multi-Agent Trading System

基于 goroutine + channel 的多 Agent 量化交易决策系统，零框架依赖。

## 架构概览

```
用户输入 (ticker)
    │
    ▼
┌──────────────────────────────────┐
│  goroutine + WaitGroup 并行分析   │
│  ├─ FundamentalAgent (基本面)     │
│  ├─ TechnicalAgent   (技术面)     │
│  └─ SentimentAgent   (情绪面)     │
└──────────────────────────────────┘
    │
    ▼
┌──────────────────────────────────┐
│  DebateAgent (牛熊辩论, 2轮)      │
│  Bull ←→ Bear → Judge 裁决       │
└──────────────────────────────────┘
    │
    ▼
┌──────────────────────────────────┐
│  RiskAgent (双层风控)             │
│  硬规则 (仓位/回撤/VaR) + LLM软判断│
└──────────────────────────────────┘
    │
    ├─ 通过 → ExecutionAgent (限价下单)
    └─ 否决 → 拒绝交易
```

## 目录结构

```
golang/
├── go.mod                                 # Go 模块定义
├── cmd/
│   └── main.go                            # 入口（组装依赖，运行编排）
└── internal/
    ├── agents/
    │   ├── agent.go                       # 分析 Agent（Fundamental/Technical/Sentiment）
    │   ├── debate_agent.go                # 牛熊辩论（Bull/Bear 多轮 + Judge）
    │   ├── risk_agent.go                  # 风控守门（硬规则 + LLM 软规则）
    │   └── execution_agent.go             # 执行下单（干运行 + 限价单）
    ├── tools/
    │   └── market_data.go                 # Yahoo Finance REST API + 缓存
    ├── graph/
    │   └── orchestrator.go                # 编排器（goroutine + channel）
    └── model/
        └── types.go                       # 数据类型定义
```

## 快速开始

```bash
# 前置要求: Go 1.21+

# 1. 配置环境变量
cp ../.env.example ../.env
# 编辑 .env，填入 OPENAI_API_KEY

# 2. 安装依赖
cd code/golang
go mod tidy

# 3. 运行（默认分析 AAPL）
go run cmd/main.go

# 4. 指定股票
go run cmd/main.go MSFT
```

## 技术栈

| 类别 | 依赖 | 用途 |
|------|------|------|
| LLM | github.com/sashabaranov/go-openai | OpenAI API 调用 |
| 配置 | github.com/joho/godotenv | .env 文件加载 |
| ID生成 | github.com/google/uuid | 幂等订单 ID |
| HTTP | net/http (标准库) | Yahoo Finance API 调用 |
| JSON | encoding/json (标准库) | 数据序列化 |
| 并发 | goroutine + sync.WaitGroup + channel | 并行 Agent 执行 |

## 核心设计

### Agent 接口

```go
type Agent interface {
    Name() string
    Analyze(ctx context.Context, ticker string) (*model.AnalysisResult, error)
}
```

所有分析 Agent 通过嵌入 `BaseLLMAgent` 复用 LLM 调用逻辑：

```go
type BaseLLMAgent struct {
    client *openai.Client
    model  string
}

// 固定温度 0.3
func (b *BaseLLMAgent) CallLLM(ctx, systemPrompt, userPrompt string) (string, error)

// 自定义温度（用于辩论 0.5、风控 0.1）
func (b *BaseLLMAgent) CallLLMWithTemperature(ctx, systemPrompt, userPrompt string, temp float32) (string, error)
```

### 并行编排

```go
var wg sync.WaitGroup
resultCh := make(chan analysisResult, len(agents))

for _, agent := range agents {
    wg.Add(1)
    go func(a Agent) {
        defer wg.Done()
        result, err := a.Analyze(ctx, ticker)
        resultCh <- analysisResult{agent: a.Name(), result: result, err: err}
    }(agent)
}

wg.Wait()
close(resultCh)
```

### 市场数据层

`MarketDataProvider` 使用 `sync.Map` 缓存，调用 Yahoo Finance REST API：

```go
provider := tools.NewMarketDataProvider()

info, err := provider.GetStockInfo("AAPL")     // PE/PB/ROE 等
bars, err := provider.GetHistory("AAPL", "6mo") // OHLCV 历史
price, err := provider.GetCurrentPrice("AAPL")  // 实时价格
news, err := provider.GetNews("AAPL")           // 新闻标题
```

### 风控参数

```go
riskCfg := agents.RiskConfigParams{
    MaxPositionSize:  0.10,  // 单票仓位上限 10%
    MaxDrawdownLimit: 0.08,  // 组合回撤限制 8%
    StopLossPct:      0.05,  // 止损百分比 5%
    TakeProfitPct:    0.10,  // 止盈百分比 10%
    MaxPortfolioRisk: 0.02,  // VaR 风险暴露 2%
}
```
