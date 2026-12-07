package com.goaerion.testcode.http.controller;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.goaerion.testcode.http.service.HttpServiceFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Twelve Data 公司基本面（Fundamentals）透传接口
 * <p>20 个端点（doc/quant/fundamentals/ 目录，文档编号与白名单一致）：
 * 响应结构差异大——对象（logo/profile/财报等）或顶层数组（4 个日历类），因此返回 Object 原样透传，
 * 不建强类型 DTO、不落库。
 * <p>用法与 {@link TechnicalIndicatorController} 一致：端点名即 API 路由（查询参数按各文档传），
 * 白名单校验避免无效请求消耗 API credits（基本面接口 credits 较高，如日历类 40/symbol）。
 * <p>注意：多数端点需 Grow（个人）/ Venture（商业）及以上套餐。
 */
@RestController
@RequestMapping("/test")
public class FundamentalsController {

        /** 基础信息与事件类（单段路由，16 个） */
        private static final Set<String> SIMPLE_ENDPOINTS = Set.of(
                        // 01-02 基础信息
                        "logo", "profile",
                        // 03/05 股东回报事件 + 04/06 日历
                        "dividends", "dividends_calendar", "splits", "splits_calendar",
                        // 07 财报收益 + 08 财报日历 + 09 IPO 日历
                        "earnings", "earnings_calendar", "ipo_calendar",
                        // 10 统计 + 11 新闻稿
                        "statistics", "press_releases",
                        // 12/14/16 三大报表（未合并口径）
                        "income_statement", "balance_sheet", "cash_flow",
                        // 18-19 高管与市值
                        "key_executives", "market_cap");

        /** 三大报表合并口径（子路径路由，3 个） */
        private static final Set<String> CONSOLIDATED_ENDPOINTS = Set.of(
                        "income_statement/consolidated", "balance_sheet/consolidated",
                        "cash_flow/consolidated");

        /** 全部 19 个基本面端点白名单（第 20 个 last_change 为带路径参数的元接口，单独校验） */
        private static final Set<String> SUPPORTED_ENDPOINTS;

        static {
                Set<String> all = new HashSet<>();
                all.addAll(SIMPLE_ENDPOINTS);
                all.addAll(CONSOLIDATED_ENDPOINTS);
                SUPPORTED_ENDPOINTS = Set.copyOf(all);
        }

        private final HttpServiceFactory httpServiceFactory;

        /**
         * Twelve Data 基本面 Base URL（见 application-twelvedata.yml 的 twelvedata.fundamentals-base-url）
         */
        @Value("${twelvedata.fundamentals-base-url}")
        private String fundamentalsBaseUrl;

        /**
         * Twelve Data API key（见 application-twelvedata.yml 的 twelvedata.apikey）
         */
        @Value("${twelvedata.apikey}")
        private String twelvedataApiKey;

        public FundamentalsController(HttpServiceFactory httpServiceFactory) {
                this.httpServiceFactory = httpServiceFactory;
        }

        /**
         * 透传调用 Twelve Data 任意基本面端点
         * <p>端点名即 API 路由（见 doc/quant/fundamentals/ 下的文档文件名），
         * 支持子路径路由（如 balance_sheet/consolidated）；
         * 除 apiKey 外的所有查询参数原样透传，专有参数按各文档传参。
         * <p>通用参数：symbol / figi / isin / cusip（标的三选一）、exchange / mic_code / country、
         * range（last/next/1m/3m/6m/ytd/1y/2y/5y/full）、start_date / end_date、
         * period（annual/quarter，财报类）、outputsize / page（日历类）、format / dp / order 等。
         *
         * <p>示例：
         * <pre>
         * /test/fundamentals/profile?symbol=AAPL
         * /test/fundamentals/dividends?symbol=AAPL&range=1y
         * /test/fundamentals/earnings?symbol=AAPL&period=quarter&outputsize=4
         * /test/fundamentals/balance_sheet/consolidated?symbol=AAPL&period=annual
         * /test/fundamentals/earnings_calendar?start_date=2026-11-16&end_date=2026-11-23   （无 symbol 返回全市场）
         * </pre>
         *
         * @param endpoint    端点名（即 API 路由），如 profile、dividends、balance_sheet/consolidated
         * @param queryParams 全部查询参数，原样透传给 Twelve Data（apiKey 由服务端覆盖）
         * @return 远端原样响应：对象或顶层数组（4 个日历类），出错时为 {code, message, status}
         */
        @GetMapping("/fundamentals/{*endpoint}")
        public Object fundamentals(
                        @PathVariable String endpoint,
                        @RequestParam Map<String, String> queryParams) {
                // {*endpoint} 捕获值带前导斜杠（如 /balance_sheet/consolidated），统一剥掉
                String route = endpoint.startsWith("/") ? endpoint.substring(1) : endpoint;

                // 0. 白名单校验，避免无效请求消耗 API credits
                if (!SUPPORTED_ENDPOINTS.contains(route)) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                        "不支持的基本面端点: " + route + "，可用端点共 "
                                                        + SUPPORTED_ENDPOINTS.size() + " 个（另含 /test/last_change/{endpoint}），"
                                                        + "见 doc/quant/fundamentals/ 目录");
                }

                // 1. 查询参数全量透传（GET，无请求体），apiKey 以服务端配置覆盖
                Map<String, Object> params = new LinkedHashMap<>(queryParams);
                params.put("apikey", twelvedataApiKey);

                // 2. Twelve Data 鉴权走 query 参数，无需额外请求头
                // 3. 响应可能是对象或顶层数组（日历类），用 Object 承载原样返回
                return httpServiceFactory.getHttpService()
                                .get(fundamentalsBaseUrl + "/" + route, params, Map.of(), Object.class);
        }

        /**
         * 数据更新时间元接口（doc 20）：查询某基本面端点的数据最近更新时间
         * <p>远端路由为 /last_change/{endpoint}，{endpoint} 是路径参数而非查询参数，
         * 如 /last_change/statistics。仅允许单段基本面端点名。
         *
         * <p>示例：/test/last_change/statistics?symbol=AAPL
         *
         * @param endpoint    基本面端点名（单段，如 statistics、earnings）
         * @param queryParams 全部查询参数，原样透传给 Twelve Data（apiKey 由服务端覆盖）
         * @return 各字段的数据更新时间（如 {updated_at: ...}），出错时为 {code, message, status}
         */
        @GetMapping("/last_change/{endpoint}")
        public Object lastChange(
                        @PathVariable String endpoint,
                        @RequestParam Map<String, String> queryParams) {
                // 0. 白名单校验：last_change 仅支持单段端点（合并口径不适用）
                if (!SIMPLE_ENDPOINTS.contains(endpoint)) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                        "不支持的 last_change 端点: " + endpoint + "，可用端点共 "
                                                        + SIMPLE_ENDPOINTS.size() + " 个");
                }

                // 1. 查询参数全量透传，apiKey 以服务端配置覆盖
                Map<String, Object> params = new LinkedHashMap<>(queryParams);
                params.put("apikey", twelvedataApiKey);

                return httpServiceFactory.getHttpService()
                                .get(fundamentalsBaseUrl + "/last_change/" + endpoint, params, Map.of(),
                                                Object.class);
        }

        /**
         * 查询当前支持的全部基本面端点名单（19 + last_change 元接口）
         */
        @GetMapping("/fundamentals-endpoints")
        public Map<String, Object> endpoints() {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("total", SUPPORTED_ENDPOINTS.size());
                result.put("基础信息（01-02）", Set.of("logo", "profile"));
                result.put("股东回报事件（03/05）", Set.of("dividends", "splits"));
                result.put("事件日历（04/06/08/09）", Set.of("dividends_calendar", "splits_calendar",
                                "earnings_calendar", "ipo_calendar"));
                result.put("财报与统计（07/10/11）", Set.of("earnings", "statistics", "press_releases"));
                result.put("三大报表（12-17）", Set.of("income_statement", "balance_sheet", "cash_flow",
                                "income_statement/consolidated", "balance_sheet/consolidated",
                                "cash_flow/consolidated"));
                result.put("公司与市场（18-19）", Set.of("key_executives", "market_cap"));
                result.put("元接口（20）", Map.of("route", "/test/last_change/{endpoint}",
                                "allowed", SIMPLE_ENDPOINTS));
                return result;
        }
}