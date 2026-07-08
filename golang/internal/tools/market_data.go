// Package tools 市场数据工具 - Yahoo Finance REST API 封装层
//
// 统一的数据获取接口，所有Agent通过此模块获取市场数据，避免重复请求和数据不一致。
//
// 面试要点：
//   - 为什么要封装而不是直接调API？统一缓存、统一异常处理、便于替换数据源
//   - 缓存策略：同一次决策流程中，同一股票的数据只拉取一次（sync.Map并发安全）
//   - 生产环境中会替换为 TimescaleDB / InfluxDB 时序数据库连接
package tools

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"sync"
	"time"
)

// StockInfo 股票基本面信息
type StockInfo struct {
	PERatio       float64 `json:"pe_ratio"`
	PBRatio       float64 `json:"pb_ratio"`
	ROE           float64 `json:"roe"`
	RevenueGrowth float64 `json:"revenue_growth"`
	ProfitMargin  float64 `json:"profit_margin"`
	DebtToEquity  float64 `json:"debt_to_equity"`
	FreeCashFlow  float64 `json:"free_cash_flow"`
	MarketCap     float64 `json:"market_cap"`
	Sector        string  `json:"sector"`
	Industry      string  `json:"industry"`
	CurrentPrice  float64 `json:"current_price"`
}

// HistoryBar 历史K线数据
type HistoryBar struct {
	Date   string  `json:"date"`
	Open   float64 `json:"open"`
	High   float64 `json:"high"`
	Low    float64 `json:"low"`
	Close  float64 `json:"close"`
	Volume int64   `json:"volume"`
}

// MarketDataProvider 市场数据提供者 - 单次分析session内缓存数据
type MarketDataProvider struct {
	cache      sync.Map
	httpClient *http.Client
}

// NewMarketDataProvider 创建市场数据提供者实例
func NewMarketDataProvider() *MarketDataProvider {
	return &MarketDataProvider{
		httpClient: &http.Client{
			Timeout: 30 * time.Second,
		},
	}
}

// yahooChartResponse Yahoo Finance Chart API 响应结构
type yahooChartResponse struct {
	Chart struct {
		Result []struct {
			Timestamp  []int64 `json:"timestamp"`
			Indicators struct {
				Quote []struct {
					Open   []float64 `json:"open"`
					High   []float64 `json:"high"`
					Low    []float64 `json:"low"`
					Close  []float64 `json:"close"`
					Volume []int64   `json:"volume"`
				} `json:"quote"`
			} `json:"indicators"`
		} `json:"result"`
		Error interface{} `json:"error"`
	} `json:"chart"`
}

// yahooQuoteSummaryResponse Yahoo Finance QuoteSummary API 响应结构
type yahooQuoteSummaryResponse struct {
	QuoteSummary struct {
		Result []struct {
			FinancialData *struct {
				CurrentPrice   *struct { Raw float64 `json:"raw"` } `json:"currentPrice"`
				RevenueGrowth  *struct { Raw float64 `json:"raw"` } `json:"revenueGrowth"`
				ProfitMargins  *struct { Raw float64 `json:"raw"` } `json:"profitMargins"`
				FreeCashflow   *struct { Raw float64 `json:"raw"` } `json:"freeCashflow"`
			} `json:"financialData"`
			DefaultKeyStatistics *struct {
				TrailingPE   *struct { Raw float64 `json:"raw"` } `json:"trailingPE"`
				PriceToBook  *struct { Raw float64 `json:"raw"` } `json:"priceToBook"`
				ReturnOnEquity *struct { Raw float64 `json:"raw"` } `json:"returnOnEquity"`
				DebtToEquity *struct { Raw float64 `json:"raw"` } `json:"debtToEquity"`
				MarketCap    *struct { Raw float64 `json:"raw"` } `json:"marketCap"`
			} `json:"defaultKeyStatistics"`
			AssetProfile *struct {
				Sector   string `json:"sector"`
				Industry string `json:"industry"`
			} `json:"assetProfile"`
		} `json:"result"`
		Error interface{} `json:"error"`
	} `json:"quoteSummary"`
}

// yahooSearchResponse Yahoo Finance Search API 响应结构
type yahooSearchResponse struct {
	News []struct {
		Title string `json:"title"`
	} `json:"news"`
}

// fetchHTTP 发送HTTP请求并返回响应体
func (m *MarketDataProvider) fetchHTTP(url string) ([]byte, error) {
	req, err := http.NewRequest("GET", url, nil)
	if err != nil {
		return nil, fmt.Errorf("创建请求失败: %w", err)
	}
	req.Header.Set("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36")

	resp, err := m.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("请求失败: %w", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("HTTP %d: %s", resp.StatusCode, resp.Status)
	}

	body, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, fmt.Errorf("读取响应失败: %w", err)
	}
	return body, nil
}

// GetStockInfo 获取股票基本面信息（PE/PB/ROE/营收增长等）
func (m *MarketDataProvider) GetStockInfo(ticker string) (*StockInfo, error) {
	cacheKey := fmt.Sprintf("info_%s", ticker)
	if cached, ok := m.cache.Load(cacheKey); ok {
		return cached.(*StockInfo), nil
	}

	url := fmt.Sprintf(
		"https://query1.finance.yahoo.com/v10/finance/quoteSummary/%s?modules=financialData,defaultKeyStatistics,assetProfile",
		ticker,
	)

	body, err := m.fetchHTTP(url)
	if err != nil {
		return nil, fmt.Errorf("获取股票信息失败: %w", err)
	}

	var resp yahooQuoteSummaryResponse
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, fmt.Errorf("解析股票信息失败: %w", err)
	}

	if len(resp.QuoteSummary.Result) == 0 {
		return nil, fmt.Errorf("未找到股票 %s 的信息", ticker)
	}

	result := resp.QuoteSummary.Result[0]
	info := &StockInfo{}

	if result.FinancialData != nil {
		if result.FinancialData.CurrentPrice != nil {
			info.CurrentPrice = result.FinancialData.CurrentPrice.Raw
		}
		if result.FinancialData.RevenueGrowth != nil {
			info.RevenueGrowth = result.FinancialData.RevenueGrowth.Raw
		}
		if result.FinancialData.ProfitMargins != nil {
			info.ProfitMargin = result.FinancialData.ProfitMargins.Raw
		}
		if result.FinancialData.FreeCashflow != nil {
			info.FreeCashFlow = result.FinancialData.FreeCashflow.Raw
		}
	}

	if result.DefaultKeyStatistics != nil {
		if result.DefaultKeyStatistics.TrailingPE != nil {
			info.PERatio = result.DefaultKeyStatistics.TrailingPE.Raw
		}
		if result.DefaultKeyStatistics.PriceToBook != nil {
			info.PBRatio = result.DefaultKeyStatistics.PriceToBook.Raw
		}
		if result.DefaultKeyStatistics.ReturnOnEquity != nil {
			info.ROE = result.DefaultKeyStatistics.ReturnOnEquity.Raw
		}
		if result.DefaultKeyStatistics.DebtToEquity != nil {
			info.DebtToEquity = result.DefaultKeyStatistics.DebtToEquity.Raw
		}
		if result.DefaultKeyStatistics.MarketCap != nil {
			info.MarketCap = result.DefaultKeyStatistics.MarketCap.Raw
		}
	}

	if result.AssetProfile != nil {
		info.Sector = result.AssetProfile.Sector
		info.Industry = result.AssetProfile.Industry
	}

	m.cache.Store(cacheKey, info)
	return info, nil
}

// GetHistory 获取股票历史K线数据
func (m *MarketDataProvider) GetHistory(ticker, period string) ([]HistoryBar, error) {
	cacheKey := fmt.Sprintf("hist_%s_%s", ticker, period)
	if cached, ok := m.cache.Load(cacheKey); ok {
		return cached.([]HistoryBar), nil
	}

	url := fmt.Sprintf(
		"https://query1.finance.yahoo.com/v8/finance/chart/%s?range=%s&interval=1d",
		ticker, period,
	)

	body, err := m.fetchHTTP(url)
	if err != nil {
		return nil, fmt.Errorf("获取历史数据失败: %w", err)
	}

	var resp yahooChartResponse
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, fmt.Errorf("解析历史数据失败: %w", err)
	}

	if resp.Chart.Error != nil {
		return nil, fmt.Errorf("Yahoo API错误: %v", resp.Chart.Error)
	}

	if len(resp.Chart.Result) == 0 {
		return nil, fmt.Errorf("未找到股票 %s 的历史数据", ticker)
	}

	result := resp.Chart.Result[0]
	if len(result.Indicators.Quote) == 0 {
		return nil, fmt.Errorf("历史数据为空")
	}

	quote := result.Indicators.Quote[0]
	bars := make([]HistoryBar, 0, len(result.Timestamp))

	for i, ts := range result.Timestamp {
		if i >= len(quote.Open) || i >= len(quote.High) || i >= len(quote.Low) || i >= len(quote.Close) {
			continue
		}

		// 跳过零值（非交易日）
		if quote.Close[i] == 0 {
			continue
		}

		bar := HistoryBar{
			Date:   time.Unix(ts, 0).UTC().Format("2006-01-02"),
			Open:   quote.Open[i],
			High:   quote.High[i],
			Low:    quote.Low[i],
			Close:  quote.Close[i],
			Volume: quote.Volume[i],
		}
		bars = append(bars, bar)
	}

	m.cache.Store(cacheKey, bars)
	return bars, nil
}

// GetCurrentPrice 获取股票当前价格
func (m *MarketDataProvider) GetCurrentPrice(ticker string) (float64, error) {
	info, err := m.GetStockInfo(ticker)
	if err != nil {
		return 0, err
	}
	return info.CurrentPrice, nil
}

// GetNews 获取股票相关新闻标题
func (m *MarketDataProvider) GetNews(ticker string) ([]string, error) {
	cacheKey := fmt.Sprintf("news_%s", ticker)
	if cached, ok := m.cache.Load(cacheKey); ok {
		return cached.([]string), nil
	}

	url := fmt.Sprintf(
		"https://query1.finance.yahoo.com/v1/finance/search?q=%s&newsCount=20",
		ticker,
	)

	body, err := m.fetchHTTP(url)
	if err != nil {
		return nil, fmt.Errorf("获取新闻失败: %w", err)
	}

	var resp yahooSearchResponse
	if err := json.Unmarshal(body, &resp); err != nil {
		return nil, fmt.Errorf("解析新闻失败: %w", err)
	}

	headlines := make([]string, 0, len(resp.News))
	for _, news := range resp.News {
		if news.Title != "" {
			headlines = append(headlines, news.Title)
		}
	}

	m.cache.Store(cacheKey, headlines)
	return headlines, nil
}

// ClearCache 清空缓存
func (m *MarketDataProvider) ClearCache() {
	m.cache.Range(func(key, _ interface{}) bool {
		m.cache.Delete(key)
		return true
	})
}
