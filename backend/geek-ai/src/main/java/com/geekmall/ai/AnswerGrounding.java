package com.geekmall.ai;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.math.BigDecimal;

/**
 * Phase C grounding: LLM final answer must only cite SPUs/prices from tool results;
 * otherwise fall back to the grounded draft.
 */
public final class AnswerGrounding {
    private static final Pattern SPU_REF = Pattern.compile("SPU\\s*#\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final String AMOUNT = "([0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)?)";
    private static final Pattern PRICE_REF = Pattern.compile("(?:[¥￥]\\s*|(?:CNY|RMB)\\s*)" + AMOUNT
            + "|" + AMOUNT + "\\s*元", Pattern.CASE_INSENSITIVE);
    private static final String[] HALLUCINATION_MARKERS = {
            "Air 14", "Vision Monitor", "演示商品", "示例商品 Air", "FakeBook"
    };

    private AnswerGrounding() {}

    public record Result(String text, boolean usedDraft, boolean strippedHallucination, List<String> issues) {}

    public static Result ground(String llmText, String draft, List<Map<String, Object>> toolResults) {
        return ground(llmText, draft, toolResults, true);
    }

    static Result groundSegment(String text, String draft, List<Map<String, Object>> toolResults) {
        return ground(text, draft, toolResults, false);
    }

    private static Result ground(String llmText, String draft, List<Map<String, Object>> toolResults, boolean complete) {
        String safeDraft = draft == null ? "" : draft.trim();
        if (llmText == null || llmText.isBlank() || llmText.startsWith("[模型回复]")) {
            return new Result(safeDraft, true, false, List.of("llm_missing_or_local"));
        }
        Allowed allowed = collectAllowed(toolResults);
        String text = llmText.trim();
        List<String> issues = new ArrayList<>();

        for (String marker : HALLUCINATION_MARKERS) {
            if (containsIgnoreCase(text, marker) && !containsIgnoreCase(safeDraft, marker)) {
                issues.add("hallucination:" + marker);
                return new Result(safeDraft, true, true, issues);
            }
        }

        Matcher spu = SPU_REF.matcher(text);
        Set<Long> badSpus = new LinkedHashSet<>();
        while (spu.find()) {
            try {
                long id = Long.parseLong(spu.group(1));
                if (!allowed.spuIds.contains(id)) badSpus.add(id);
            } catch (NumberFormatException e) {
                return new Result(safeDraft, true, false, List.of("invalid_spu"));
            }
        }
        if (!badSpus.isEmpty()) {
            issues.add("ungrounded_spu:" + badSpus);
            return new Result(safeDraft, true, false, issues);
        }

        // If tools returned products but LLM dropped all of them and invented free-form pitch, prefer draft.
        final String groundedCandidate = text;
        if (complete && !allowed.titles.isEmpty() && !safeDraft.isBlank()) {
            boolean mentionsAnyTitle = allowed.titles.stream().anyMatch(t -> containsIgnoreCase(groundedCandidate, t));
            boolean draftMentions = allowed.titles.stream().anyMatch(t -> containsIgnoreCase(safeDraft, t));
            if (draftMentions && !mentionsAnyTitle && groundedCandidate.length() > 40) {
                issues.add("dropped_tool_products");
                return new Result(safeDraft, true, false, issues);
            }
        }

        Matcher prices = PRICE_REF.matcher(groundedCandidate);
        while (prices.find()) {
            String amount = prices.group(1) == null ? prices.group(2) : prices.group(1);
            BigDecimal price = new BigDecimal(amount.replace(",", "")).stripTrailingZeros();
            if (!allowed.prices.contains(price)) {
                if (allowed.budgets.contains(price) && isBudgetContext(groundedCandidate, prices.start(), prices.end())) {
                    continue;
                }
                return new Result(safeDraft, true, false, List.of("ungrounded_price:" + price));
            }
        }

        return new Result(groundedCandidate, false, false, issues);
    }

    private static Allowed collectAllowed(List<Map<String, Object>> toolResults) {
        Set<Long> spus = new LinkedHashSet<>();
        Set<BigDecimal> prices = new LinkedHashSet<>();
        Set<BigDecimal> budgets = new LinkedHashSet<>();
        Set<String> titles = new LinkedHashSet<>();
        if (toolResults == null) return new Allowed(spus, prices, budgets, titles);
        for (Map<String, Object> tr : toolResults) {
            if (!"SUCCESS".equals(tr.get("status"))) continue;
            String name = String.valueOf(tr.get("toolName"));
            if ("search_products".equals(name) && tr.get("arguments") instanceof Map<?, ?> args) {
                addPrice(budgets, args.get("budget"));
                addPrice(budgets, args.get("priceMax"));
                addPrice(budgets, args.get("priceMin"));
            }
            Object result = tr.get("result");
            if (!(result instanceof Map<?, ?> rm)) continue;
            if ("search_products".equals(name)) {
                addPrice(budgets, rm.get("budget"));
                addPrice(budgets, rm.get("priceMax"));
                addPrice(budgets, rm.get("priceMin"));
                collectFromSearch(rm, spus, prices, titles);
            } else if ("compare_products".equals(name)) {
                collectFromCompare(rm, spus, prices, titles);
            } else if ("get_product_detail".equals(name)) {
                collectFromDetail(rm, spus, prices, titles);
            } else if ("get_user_orders".equals(name) || "get_order_detail".equals(name) || "get_logistics".equals(name)) {
                collectFromOrders(rm, prices);
            }
        }
        return new Allowed(spus, prices, budgets, titles);
    }

    @SuppressWarnings("unchecked")
    private static void collectFromSearch(Map<?, ?> rm, Set<Long> spus, Set<BigDecimal> prices, Set<String> titles) {
        Object data = rm.get("data");
        Object items = data instanceof Map<?, ?> dm ? dm.get("items") : data;
        if (!(items instanceof List<?> list)) return;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Object id = m.get("id");
            if (id == null) id = m.get("spuId");
            if (id instanceof Number n) spus.add(n.longValue());
            addPrice(prices, m.get("minPrice"));
            addPrice(prices, m.get("maxPrice"));
            addPrice(prices, m.get("price"));
            Object title = m.get("title");
            if (title != null) titles.add(String.valueOf(title));
        }
    }

    @SuppressWarnings("unchecked")
    private static void collectFromCompare(Map<?, ?> rm, Set<Long> spus, Set<BigDecimal> prices, Set<String> titles) {
        Object items = rm.get("items");
        if (!(items instanceof List<?> list)) return;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> row)) continue;
            Object sid = row.get("spuId");
            if (sid instanceof Number n) spus.add(n.longValue());
            Object detail = row.get("detail");
            if (detail instanceof Map<?, ?> d) {
                Object id = d.get("id");
                if (id instanceof Number n) spus.add(n.longValue());
                addPrice(prices, d.get("minPrice"));
                addPrice(prices, d.get("maxPrice"));
                addPrice(prices, d.get("price"));
                collectSkuPrices(d.get("skus"), prices);
                if (d.get("title") != null) titles.add(String.valueOf(d.get("title")));
            }
        }
    }

    private static void collectFromDetail(Map<?, ?> rm, Set<Long> spus, Set<BigDecimal> prices, Set<String> titles) {
        Object data = rm.get("data");
        if (!(data instanceof Map<?, ?> d)) return;
        Object id = d.get("id");
        if (id == null) id = d.get("spuId");
        if (id instanceof Number n) spus.add(n.longValue());
        addPrice(prices, d.get("minPrice"));
        addPrice(prices, d.get("maxPrice"));
        addPrice(prices, d.get("price"));
        collectSkuPrices(d.get("skus"), prices);
        if (d.get("title") != null) titles.add(String.valueOf(d.get("title")));
    }

    private static void collectSkuPrices(Object skusRaw, Set<BigDecimal> prices) {
        if (!(skusRaw instanceof List<?> list)) return;
        for (Object o : list) {
            if (o instanceof Map<?, ?> sku) {
                addPrice(prices, sku.get("price"));
            }
        }
    }

    private static void collectFromOrders(Map<?, ?> rm, Set<BigDecimal> prices) {
        for (Object container : new Object[]{rm.get("data"), rm.get("orders"), rm.get("order")}) {
            if (container instanceof Map<?, ?> m) {
                addOrderAmounts(m, prices);
            } else if (container instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) addOrderAmounts(m, prices);
                }
            }
        }
    }

    private static void addOrderAmounts(Map<?, ?> m, Set<BigDecimal> prices) {
        addPrice(prices, m.get("payAmount"));
        addPrice(prices, m.get("totalAmount"));
        addPrice(prices, m.get("amount"));
        if (m.get("items") instanceof List<?> items) {
            for (Object it : items) {
                if (it instanceof Map<?, ?> im) {
                    addPrice(prices, im.get("price"));
                    addPrice(prices, im.get("payAmount"));
                    addPrice(prices, im.get("totalAmount"));
                }
            }
        }
    }

    private static void addPrice(Set<BigDecimal> prices, Object v) {
        if (v instanceof Number n) prices.add(new BigDecimal(n.toString()).stripTrailingZeros());
    }

    private static boolean containsIgnoreCase(String hay, String needle) {
        if (hay == null || needle == null || needle.isBlank()) return false;
        return hay.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    private static boolean isBudgetContext(String text, int start, int end) {
        String before = text.substring(Math.max(0, start - 16), start).toLowerCase(Locale.ROOT);
        String after = text.substring(end, Math.min(text.length(), end + 12)).toLowerCase(Locale.ROOT);
        return before.contains("预算") || before.contains("不超过") || before.contains("低于") || before.contains("under")
                || before.contains("within") || before.contains("budget")
                || after.contains("以内") || after.contains("以下") || after.contains("左右") || after.contains("预算")
                || after.contains("之内");
    }

    private record Allowed(Set<Long> spuIds, Set<BigDecimal> prices, Set<BigDecimal> budgets, Set<String> titles) {}
}
