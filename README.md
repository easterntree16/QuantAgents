# Multi-Agent Trading System — 三语言实现

本项目用 **Python、Java、Go** 三种语言实现了同一个多 Agent 量化交易决策系统，展示不同技术栈下的架构设计。

## 系统流水线

```
                    ┌─ FundamentalAgent (基本面) ─┐
输入 (ticker) ──→   ├─ TechnicalAgent   (技术面) ─┼──→ DebateAgent ──→ RiskAgent ──→ ExecutionAgent
                    └─ SentimentAgent   (情绪面) ─┘      (辩论)        (风控)        (执行)
```

## 三语言对比

| 维度 | Python | Java | Go |
|------|--------|------|-----|
| 编排框架 | LangGraph StateGraph | Spring AI + StructuredTaskScope | goroutine + channel |
| 市场数据 | yfinance 库 | Yahoo Finance REST API | Yahoo Finance REST API |
| LLM SDK | langchain-openai | Spring AI | go-openai |
| 数据模型 | dataclass (frozen) | record (不可变) | struct (可变) |
| 并发模型 | 框架自动并行 | Virtual Thread | goroutine |
| 依赖数量 | 15 | 6 | 3 |

## 快速开始

所有实现共享同一个 `.env` 配置文件：

```bash
# 在 code/ 目录下创建 .env
cp .env.example .env
# 编辑 .env，填入 OPENAI_API_KEY
```

然后选择一个语言版本运行：

```bash
# Python
cd python && pip install -r requirements.txt && python -m graph.trading_graph

# Java
cd java && mvn compile && mvn exec:java -Dexec.mainClass="com.trading.TradingApplication"

# Go
cd golang && go mod tidy && go run cmd/main.go
```

## 目录结构

```
code/
├── .env.example           # 环境变量模板
├── python/                # Python 实现（参考实现，功能最完整）
│   ├── README.md
│   ├── agents/            # 6 个 Agent
│   ├── tools/             # 市场数据 + 指标计算 + NLP
│   ├── graph/             # LangGraph 编排
│   └── backtest/          # 回测引擎
├── java/                  # Java 实现（Spring AI + Virtual Thread）
│   ├── README.md
│   ├── agents/            # 6 个 Agent
│   ├── tools/             # MarketDataProvider
│   ├── graph/             # StructuredTaskScope 编排
│   └── model/             # record 数据模型
└── golang/                # Go 实现（零框架依赖）
    ├── README.md
    ├── cmd/               # 入口
    └── internal/
        ├── agents/        # 6 个 Agent
        ├── tools/         # MarketDataProvider
        ├── graph/         # goroutine 编排
        └── model/         # 数据类型
```

## 设计原则

1. **统一架构** — 三个语言实现相同的 6-Agent 流水线
2. **统一数据源** — 均通过 Yahoo Finance 获取真实市场数据
3. **统一风控** — 硬规则（确定性代码）+ LLM 软规则（温度 0.1）
4. **统一辩论** — Bull/Bear 多轮对抗 + Judge 裁决（温度 0.5）
