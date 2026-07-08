# Python 实现 — Multi-Agent Trading System

基于 LangGraph 的多 Agent 量化交易决策系统，是三个语言实现中的**参考实现**。

## 架构概览

```
用户输入 (ticker)
    │
    ▼
┌──────────────────────────────────┐
│  Fan-out 并行分析                 │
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
python/
├── config/
│   └── settings.py              # 集中配置（LLM/风控/回测/Alpaca）
├── agents/
│   ├── fundamental_agent.py     # 基本面分析（yfinance PE/PB/ROE）
│   ├── technical_agent.py       # 技术面分析（MACD/RSI/BBands/SMA）
│   ├── sentiment_agent.py       # 情绪面分析（新闻/持仓/评级）
│   ├── debate_agent.py          # 牛熊辩论（Bull/Bear 多轮 + Judge）
│   ├── risk_agent.py            # 风控守门（硬规则 + LLM 软规则）
│   └── execution_agent.py       # 执行下单（Alpaca / 干运行）
├── tools/
│   ├── market_data.py           # 市场数据（yfinance 封装 + 缓存）
│   ├── technical_indicators.py  # 技术指标计算（pandas_ta）
│   └── sentiment_tools.py       # 情绪分析工具（TextBlob NLP）
├── graph/
│   └── trading_graph.py         # LangGraph 编排（StateGraph）
├── backtest/
│   └── backtester.py            # 回测引擎（RSI+MACD 信号）
└── tests/                       # 测试目录
```

## 快速开始

```bash
# 1. 安装依赖
cd code/python
pip install -r requirements.txt

# 2. 配置环境变量
cp ../.env.example ../.env
# 编辑 .env，填入 OPENAI_API_KEY

# 3. 运行交易决策
python -m graph.trading_graph

# 4. 运行回测
python -m backtest.backtester
```

## 核心依赖

| 类别 | 依赖 | 用途 |
|------|------|------|
| 编排 | langgraph, langchain, langchain-openai | Agent 编排 + LLM 调用 |
| 数据 | yfinance, pandas, numpy, pandas-ta | 市场数据 + 指标计算 |
| NLP | textblob | 新闻情感分析 |
| 交易 | alpaca-trade-api | Alpaca 纸交易 API |
| 基础 | python-dotenv, pydantic, requests | 配置/校验/HTTP |

## LLM 温度差异化

| Agent | 温度 | 原因 |
|-------|------|------|
| 分析类 (Fundamental/Technical/Sentiment) | 0.3 | 平衡创造性与一致性 |
| 辩论类 (Debate Bull/Bear) | 0.5 | 鼓励多样化论点 |
| 风控类 (Risk) | 0.1 | 保守判断，减少幻觉 |

## 风控硬规则（确定性代码，不可被 LLM 绕过）

| 规则 | 阈值 | 触发后果 |
|------|------|---------|
| 单票仓位上限 | ≤ 10% | 拒绝交易 |
| 组合回撤限制 | ≤ 8% | 拒绝交易 |
| VaR 风险暴露 | ≤ 2% | 拒绝交易 |
