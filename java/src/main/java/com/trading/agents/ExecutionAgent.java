package com.trading.agents;

import com.trading.model.DebateResult;
import com.trading.model.ExecutionResult;
import com.trading.model.RiskAssessment;
import com.trading.model.TradingState;
import com.trading.tools.MarketDataProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 执行Agent - 模拟下单（Dry Run）
 *
 * 面试要点：
 * - 干跑模式：不实际下单，模拟成交
 * - 滑点模拟：0.2% 限价偏移
 * - 条件执行：仅在风控通过且信号非HOLD时下单
 */
@Component("executionAgent")
public class ExecutionAgent implements TradingAgent {

    private static final Logger log = LoggerFactory.getLogger(ExecutionAgent.class);

    private static final double SLIPPAGE_PCT = 0.002; // 0.2%
    private static final double DRY_RUN_FILL_ADJUSTMENT = 0.001; // 0.1% fill adjustment

    private final MarketDataProvider marketData;

    public ExecutionAgent(MarketDataProvider marketData) {
        this.marketData = marketData;
    }

    @Override
    public String name() { return "execution"; }

    @Override
    public void process(TradingState state) {
        String ticker = state.getTicker();
        RiskAssessment risk = state.getRiskAssessment();
        DebateResult debate = state.getDebateResult();

        try {
            // Guard: risk assessment must exist
            if (risk == null) {
                state.setExecutionResult(new ExecutionResult(
                    null, ticker, "NONE", 0, "RISK_REJECTED",
                    null, 0.0, "风控评估缺失"
                ));
                return;
            }

            // Guard: risk must be approved
            if (!risk.approved()) {
                state.setExecutionResult(new ExecutionResult(
                    null, ticker, "NONE", 0, "RISK_REJECTED",
                    null, 0.0, "风控否决: " + risk.reasoning()
                ));
                return;
            }

            // Guard: debate result must exist
            if (debate == null) {
                state.setExecutionResult(new ExecutionResult(
                    null, ticker, "NONE", 0, "NO_ACTION",
                    null, 0.0, "辩论结果缺失"
                ));
                return;
            }

            String signal = debate.finalSignal();

            // HOLD signal -> no action
            if ("HOLD".equals(signal)) {
                state.setExecutionResult(new ExecutionResult(
                    null, ticker, "HOLD", 0, "NO_ACTION",
                    null, 0.0, "信号为HOLD，不执行交易"
                ));
                return;
            }

            double currentPrice = marketData.getCurrentPrice(ticker);
            if (currentPrice <= 0) {
                state.setExecutionResult(new ExecutionResult(
                    null, ticker, signal, 0, "ERROR",
                    null, 0.0, "无法获取当前价格"
                ));
                return;
            }

            // Determine side
            String side = "BUY".equals(signal) ? "BUY" : "SELL";

            // Compute quantity
            double portfolioValue = state.getPortfolioValue();
            double positionPct = risk.adjustedPositionPct();
            double positionValue = portfolioValue * positionPct;
            int quantity = (int) Math.floor(positionValue / currentPrice);

            if (quantity <= 0) {
                state.setExecutionResult(new ExecutionResult(
                    null, ticker, side, 0, "NO_ACTION",
                    null, 0.0, "计算数量为0，仓位不足"
                ));
                return;
            }

            // Generate order ID
            String orderId = "MAT-" + UUID.randomUUID().toString().substring(0, 8);

            // Compute limit price with slippage
            double limitPrice;
            if ("BUY".equals(side)) {
                limitPrice = currentPrice * (1 + SLIPPAGE_PCT);
            } else {
                limitPrice = currentPrice * (1 - SLIPPAGE_PCT);
            }

            // Dry run: simulate fill
            double filledPrice;
            if ("BUY".equals(side)) {
                filledPrice = currentPrice * (1 + DRY_RUN_FILL_ADJUSTMENT);
            } else {
                filledPrice = currentPrice * (1 - DRY_RUN_FILL_ADJUSTMENT);
            }

            double slippage = Math.abs(filledPrice - currentPrice) / currentPrice;

            String message = String.format(
                "[DRY RUN] %s %d股 %s @ %.2f (限价: %.2f, 滑点: %.4f%%)",
                side, quantity, ticker, filledPrice, limitPrice, slippage * 100
            );
            log.info(message);

            state.setExecutionResult(new ExecutionResult(
                orderId, ticker, side, quantity, "FILLED_DRY_RUN",
                filledPrice, slippage, message
            ));

        } catch (Exception e) {
            log.warn("Execution failed for {}: {}", ticker, e.getMessage());
            state.setExecutionResult(new ExecutionResult(
                null, ticker, "ERROR", 0, "ERROR",
                null, 0.0, "执行异常: " + e.getMessage()
            ));
        }
    }
}
