# Java 实现 — Multi-Agent Trading System

基于 Spring AI + Java 21 Virtual Thread 的多 Agent 量化交易决策系统。

## 架构概览

```
用户输入 (ticker)
    │
    ▼
┌──────────────────────────────────┐
│  StructuredTaskScope 并行分析     │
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
java/
├── pom.xml                              # Maven 构建配置
└── src/main/java/com/trading/
    ├── TradingApplication.java          # Spring Boot 入口
    ├── agents/
    │   ├── TradingAgent.java            # Agent 接口定义
    │   ├── FundamentalAgent.java        # 基本面分析（Yahoo Finance API）
    │   ├── TechnicalAgent.java          # 技术面分析（SMA/RSI/MACD/BB）
    │   ├── SentimentAgent.java          # 情绪面分析（新闻 + LLM）
    │   ├── DebateAgent.java             # 牛熊辩论（Bull/Bear 多轮 + Judge）
    │   ├── RiskAgent.java               # 风控守门（硬规则 + LLM 软规则）
    │   └── ExecutionAgent.java          # 执行下单（干运行 + 限价单）
    ├── tools/
    │   └── MarketDataProvider.java      # Yahoo Finance REST API + 缓存
    ├── config/
    │   └── TradingConfig.java           # 风控参数配置
    ├── graph/
    │   └── TradingOrchestrator.java     # 编排器（StructuredTaskScope）
    └── model/
        ├── AnalysisResult.java          # 分析结果 record
        ├── DebateResult.java            # 辩论结果 record
        ├── RiskAssessment.java          # 风险评估 record
        ├── ExecutionResult.java         # 执行结果 record
        └── TradingState.java            # 全局状态
```

## 快速开始

```bash
# 前置要求: JDK 21+, Maven

# 1. 配置环境变量
cp ../.env.example ../.env
# 编辑 .env，填入 OPENAI_API_KEY

# 2. 编译
cd code/java
mvn compile

# 3. 运行
mvn exec:java -Dexec.mainClass="com.trading.TradingApplication"
```

## 技术栈

| 类别 | 技术 | 用途 |
|------|------|------|
| 框架 | Spring Boot 3.3 | IoC / DI / 自动配置 |
| LLM | Spring AI (OpenAI) | Agent 智能决策 |
| 并发 | StructuredTaskScope (Java 21) | 虚拟线程并行执行 |
| HTTP | RestTemplate | Yahoo Finance API 调用 |
| JSON | Jackson ObjectMapper | LLM 响应解析 |
| 数据模型 | record 类型 | 不可变数据传输 |

## 核心设计

### Agent 注入策略

分析类 Agent（Fundamental/Technical/Sentiment）通过 `List<TradingAgent>` 自动收集：

```java
// Spring 自动注入所有 @Component 的 TradingAgent 实现
public TradingOrchestrator(List<TradingAgent> analysisAgents, ...)
```

特定 Agent 通过 `@Qualifier` 精确注入：

```java
@Qualifier("debateAgent") DebateAgent debateAgent,
@Qualifier("riskAgent") RiskAgent riskAgent,
@Qualifier("executionAgent") ExecutionAgent executionAgent
```

### 并行执行

```java
try (var scope = new StructuredTaskScope.ShutdownOnFailure()) {
    for (TradingAgent agent : analysisAgents) {
        scope.fork(() -> { agent.process(state); return null; });
    }
    scope.join();
    scope.throwIfFailed();
}
```

### 市场数据层

`MarketDataProvider` 封装 Yahoo Finance REST API，使用 `ConcurrentHashMap` 缓存：

- `getStockInfo(ticker)` — PE/PB/ROE/市值等基本面数据
- `getHistory(ticker, period)` — OHLCV 历史价格
- `getCurrentPrice(ticker)` — 实时价格
- `getNews(ticker)` — 新闻标题列表

### JSON 解析

所有 Agent 使用 Jackson `ObjectMapper` + `extractJson()` 辅助方法，从 LLM 响应中提取 JSON：

```java
private static final ObjectMapper mapper = new ObjectMapper();

private JsonNode extractJson(String text) {
    // 处理 LLM 响应中的 markdown 代码块包裹
    String cleaned = text.replaceAll("```json\\s*", "").replaceAll("```\\s*", "").trim();
    return mapper.readTree(cleaned);
}
```
