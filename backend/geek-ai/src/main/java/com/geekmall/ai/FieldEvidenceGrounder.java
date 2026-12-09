package com.geekmall.ai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Field-level evidence grounding and model/entity disambiguation.
 * Distinguishes "doc mentions product/topic" from "doc explicitly supports requested field/value".
 */
public final class FieldEvidenceGrounder {
    private static final Pattern LIVE_PRICE_QUERY = Pattern.compile(
            "(?:价格|售价|参考价|多少钱|报价|现价|原价|几元|多少元|精确到元|怎么卖|\\bprice\\b|\\bcost\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RULE_FEE_QUERY = Pattern.compile("(?:运费|邮费|税率|增值税|关税|手续费)");
    private static final Pattern DOC_PRICE_SPAN = Pattern.compile(
            "(?:[¥￥]\\s*|\\b(?:CNY|RMB)\\s*)[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)?|"
                    + "[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)?\\s*元(?!\\s*(?:以内|以下|以上))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MODEL_TOKEN = Pattern.compile(
            "(?:极客本\\s*(?:Air|Pro|Max|Mini|Ultra)\\s*\\d{1,2}[A-Za-z]*|"
                    + "NovaBuds\\s*(?:Pro|Lite|Air|Max|SE)\\b|"
                    + "Nova\\s*Phone\\s*\\d{1,2}[A-Za-z]*|"
                    + "Geek\\s*Band\\s*\\d{1,2}[A-Za-z]*|"
                    + "极客显示器\\s*[A-Za-z0-9]+|"
                    + "\\b(?:Air|Pro|Max|Mini|Ultra|Book|Phone|Pad|Buds|Band)\\s*\\d{1,2}[A-Za-z]*\\b|"
                    + "\\b\\d{2}[UuKkMm]\\b)",
            Pattern.CASE_INSENSITIVE);
    private static final Set<String> STOP_TERMS = Set.of(
            "什么", "多少", "怎么", "如何", "哪些", "是否", "可以", "能否", "应该", "需要",
            "请问", "一下", "关于", "规则", "说明书", "参数", "当前", "版本", "记录",
            "商品", "数码", "支持", "使用", "进行", "或者", "以及", "一个", "这个", "那个",
            "这款", "电脑", "笔记本", "手机", "耳机", "显示器", "平台", "官方", "用户", "店铺"
    );

    private static final List<FieldRequirement> REQUIREMENTS = List.of(
            // Specific multi-word/sub-field requirements first
            req("VRAM", "显卡显存 (VRAM)",
                    "(?:显存|vram)", "(?:显存|vram|gddr)"),
            req("GPU", "显卡规格",
                    "(?:显卡|gpu|独显|核显|集显)", "(?:显卡|gpu|rtx|gtx|radeon|arc|核显|集显|独显)"),
            req("MEMORY_UPGRADE", "内存更换/扩展能力",
                    "(?:(?:内存|硬盘|ssd).{0,8}(?:更换|升级|扩展|加装|插槽|板载|焊死)|(?:更换|升级|扩展|加装).{0,8}(?:内存|硬盘|ssd))",
                    "(?:更换|升级|扩展|加装|插槽|板载|焊死|可拆卸|不可更换)"),
            req("BIOS_PASSWORD", "出厂 BIOS/默认密码",
                    "(?:bios|出厂密码|默认密码|开机密码)", "(?:bios|出厂密码|默认密码)"),
            req("WIRELESS_CHARGING", "无线充电支持",
                    "(?:无线充电|无线充|qi)", "(?:无线充电|无线充|qi)"),
            req("WATERPROOF", "防水防尘等级认证",
                    "(?:防水|防尘|ip\\d|涉水)", "(?:防水|防尘|ip[56][0-9]|atm)"),
            req("OUTLET_PHONE", "网点/客服热线电话",
                    "(?:电话|热线|网点|400|座机|拨打)", "(?:电话|热线|400-|网点|联系方式)"),
            req("DISPLAY_REFRESH", "屏幕刷新率 (Hz)",
                    "(?:刷新率|hz|赫兹)", "(?:hz|刷新率|高刷)"),
            req("DISPLAY_COLOR_GAMUT", "屏幕色域",
                    "(?:色域|srgb|dci-p3)", "(?:色域|srgb|dci-p3)"),
            req("DISPLAY_BRIGHTNESS", "屏幕亮度",
                    "(?:亮度|尼特|nit)", "(?:亮度|尼特|nit)"),
            req("REFUND_ARRIVAL_SLA", "退款到账时限",
                    "(?:(?:退款|退回).{0,12}(?:多久|几小时|几个小时|几天|工作日|时限|到账)|到账.{0,8}(?:多久|几小时|几个小时|几天|时间|时限))",
                    "(?:(?:\\d+|一|两|三|24|48|72)\\s*(?:小时|工作日|天|分钟).{0,10}(?:到账|原路退回|退回)|(?:到账|原路退回).{0,30}(?:\\d+|一|两|三|24|48|72)\\s*(?:小时|工作日|天|分钟))"),
            req("INVOICE_TAX_RATE", "发票增值税税率",
                    "(?:税率|增值税)", "(?:税率|增值税|\\d+%)"),
            req("SHIPPING_FEE", "退货运费承担/金额",
                    "(?:运费|邮费|运费险)", "(?:运费|邮费|运费险)"),
            req("COUPON_POINTS", "积分与优惠券叠加规则",
                    "(?:积分|优惠券|满减|叠加)", "(?:积分|优惠券|满减|叠加)"),
            req("OVERSEAS_CUSTOMS", "海外订单关税/清关规则",
                    "(?:海外|境外|清关|关税|跨境)", "(?:海外|境外|清关|关税|跨境)"),
            // Core product specs
            req("MEMORY", "内存规格",
                    "(?:内存|ram|lpddr|ddr)", "(?:内存|lpddr|ddr|ram)"),
            req("CPU", "处理器 (CPU)",
                    "(?:处理器|cpu|芯片)", "(?:cpu|处理器|酷睿|ultra|ryzen|骁龙|芯片|m[1-4])"),
            req("STORAGE", "存储/固态硬盘",
                    "(?:固态|硬盘|ssd|nvme|存储空间|存储容量|存储规格|ufs)", "(?:ssd|硬盘|存储|nvme|ufs)"),
            req("DISPLAY", "屏幕尺寸/分辨率",
                    "(?:屏幕|显示屏|英寸|分辨率|2\\.8k|4k|oled)", "(?:屏|英寸|分辨率|2\\.8k|4k|oled|ips|miniled)"),
            req("BATTERY_CHARGE", "续航与快充",
                    "(?:续航|电池|快充|pd|充电|充至|充到|电量)", "(?:续航|电池|快充|pd|充电|mah|瓦|小时)"),
            req("PORTS", "机身接口",
                    "(?:接口|雷电|hdmi|sd卡|sd|usb|type-c)", "(?:接口|雷电|hdmi|sd|usb|type-c)"),
            req("WEIGHT", "整机重量",
                    "(?:多重|重量|几克|多少克|几kg|多少kg)", "(?:kg|克|重量)"),
            req("USAGE_SCENARIO", "适用场景",
                    "(?:使用场景|适合什么|用途|轻度创作)", "(?:适合|办公|创作|游戏|学习|场景)"),
            // Core platform policy rules
            req("WARRANTY", "官方质保期限",
                    "(?:质保|保修)", "(?:质保|保修)"),
            req("AFTERSALE_RETURN", "无理由退货条件",
                    "(?:无理由|退货条件|配件|完好|退货规则)", "(?:无理由|退货|完好|配件)"),
            req("AFTERSALE_PROCESS", "退款类型与售后流程",
                    "(?:仅退款|退货退款|物流单号|运单号|正式退款|直接退款|退款类型|售后机器人)", "(?:仅退款|退货退款|物流单号|正式退款)"),
            req("PAYMENT_INVOICE", "支付确认与发票申请",
                    "(?:支付|收银台|微信|支付宝|模拟支付|发票)", "(?:支付|收银台|微信|支付宝|模拟|发票)")
    );

    private FieldEvidenceGrounder() {}

    public record FieldRequirement(String code, String displayName, Pattern queryPattern, Pattern evidencePattern) {}

    public record Assessment(boolean supported, String reason, String missingField, double lexicalCoverage) {}

    public static boolean isLivePricingQuery(String query) {
        if (query == null || query.isBlank()) return false;
        if (RULE_FEE_QUERY.matcher(query).find()) return false;
        return LIVE_PRICE_QUERY.matcher(query).find();
    }

    /** Redact stale price literals inside knowledge chunks so they are never treated as live SKU prices. */
    public static String redactDocPrices(String snippet) {
        if (snippet == null || snippet.isBlank()) return "";
        return DOC_PRICE_SPAN.matcher(snippet).replaceAll("[知识文档参考价已屏蔽，以实时SKU接口报价为准]");
    }

    public static List<FieldRequirement> extractRequirements(String query) {
        if (query == null || query.isBlank()) return List.of();
        List<FieldRequirement> matched = new ArrayList<>();
        for (FieldRequirement r : REQUIREMENTS) {
            if (r.queryPattern().matcher(query).find()) {
                matched.add(r);
            }
        }
        return matched;
    }

    public static String describeRequestedField(String query, String scope) {
        if ("PRODUCT".equals(scope) && isLivePricingQuery(query)) {
            return "实时商品售价";
        }
        List<FieldRequirement> reqs = extractRequirements(query);
        if (!reqs.isEmpty()) {
            return reqs.stream().map(FieldRequirement::displayName).distinct()
                    .reduce((a, b) -> a + "、" + b).orElse("请求参数");
        }
        return "所询问的具体信息";
    }

    public static boolean supports(String query, String scope, HybridRagService.Citation citation) {
        return assess(query, scope, citation, 0.30).supported();
    }

    public static Assessment assess(String query, String scope, HybridRagService.Citation citation,
                                    double minFallbackCoverage) {
        if (query == null || query.isBlank() || citation == null) {
            return new Assessment(false, "EMPTY_INPUT", "请求信息", 0.0);
        }
        return assessText(query, scope,
                (citation.documentTitle() == null ? "" : citation.documentTitle())
                        + "\n" + (citation.snippet() == null ? "" : citation.snippet()),
                minFallbackCoverage);
    }

    public static Assessment assessText(String query, String scope, String docText,
                                        double minFallbackCoverage) {
        if (query == null || query.isBlank() || docText == null || docText.isBlank()) {
            return new Assessment(false, "EMPTY_INPUT", "请求信息", 0.0);
        }

        // 1. Live product pricing must come from authoritative SKU API, never knowledge docs.
        if ("PRODUCT".equals(scope) && isLivePricingQuery(query)) {
            return new Assessment(false, "PRICE_REQUIRES_LIVE_API", "实时商品售价", 0.0);
        }

        // 2. Model / near-neighbor entity disambiguation.
        Set<String> queryModels = extractModels(query);
        Set<String> docModels = extractModels(docText);
        if (!queryModels.isEmpty()) {
            if (!docModels.isEmpty() && Collections.disjoint(queryModels, docModels)) {
                return new Assessment(false, "MODEL_MISMATCH", describeRequestedField(query, scope), 0.0);
            }
            if (docModels.isEmpty() && "PRODUCT".equals(scope)) {
                return new Assessment(false, "MODEL_NOT_MENTIONED", describeRequestedField(query, scope), 0.0);
            }
        }

        double coverage = lexicalCoverage(query, docText);

        // 3. Field-level explicit evidence span check.
        List<FieldRequirement> requirements = extractRequirements(query);
        if (!requirements.isEmpty()) {
            List<String> missing = new ArrayList<>();
            for (FieldRequirement req : requirements) {
                if (!req.evidencePattern().matcher(docText).find()) {
                    missing.add(req.displayName());
                }
            }
            if (!missing.isEmpty()) {
                return new Assessment(false, "MISSING_FIELD_EVIDENCE", String.join("、", missing), coverage);
            }
            return new Assessment(true, "FIELD_SUPPORTED", null, coverage);
        }

        // 4. Fallback lexical term coverage for unforeseen open-ended queries.
        if (coverage < minFallbackCoverage) {
            return new Assessment(false, "LOW_TERM_COVERAGE", describeRequestedField(query, scope), coverage);
        }
        return new Assessment(true, "LEXICAL_SUPPORTED", null, coverage);
    }

    static Set<String> extractModels(String text) {
        if (text == null || text.isBlank()) return Set.of();
        Set<String> models = new LinkedHashSet<>();
        Matcher m = MODEL_TOKEN.matcher(text);
        while (m.find()) {
            String raw = m.group().toLowerCase(Locale.ROOT)
                    .replace("极客本", "")
                    .replace("极客显示器", "")
                    .replaceAll("\\s+", "");
            if (!raw.isBlank() && !raw.matches("(?:2\\.8k|4k|32gb|16gb|1tb|24h)")) {
                models.add(raw);
            }
        }
        return models;
    }

    static double lexicalCoverage(String query, String docText) {
        Set<String> queryTerms = meaningfulTerms(query);
        if (queryTerms.isEmpty()) return 0.0;
        String normalizedDoc = normalize(docText);
        int hits = 0;
        for (String term : queryTerms) {
            if (normalizedDoc.contains(term)) hits++;
        }
        return hits / (double) queryTerms.size();
    }

    private static Set<String> meaningfulTerms(String text) {
        String cleaned = MODEL_TOKEN.matcher(text).replaceAll(" ");
        Set<String> terms = new LinkedHashSet<>();
        Matcher ascii = Pattern.compile("[a-z0-9]{2,}", Pattern.CASE_INSENSITIVE).matcher(cleaned);
        while (ascii.find()) {
            String t = ascii.group().toLowerCase(Locale.ROOT);
            if (!STOP_TERMS.contains(t)) terms.add(t);
        }
        Matcher cjkRuns = Pattern.compile("[\\u4e00-\\u9fa5]{2,}").matcher(cleaned);
        while (cjkRuns.find()) {
            String run = cjkRuns.group();
            for (int i = 0; i <= run.length() - 2; i++) {
                String bg = run.substring(i, i + 2);
                if (!STOP_TERMS.contains(bg)) terms.add(bg);
            }
        }
        return terms;
    }

    private static String normalize(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    private static FieldRequirement req(String code, String displayName, String queryRegex, String evidenceRegex) {
        return new FieldRequirement(code, displayName,
                Pattern.compile(queryRegex, Pattern.CASE_INSENSITIVE),
                Pattern.compile(evidenceRegex, Pattern.CASE_INSENSITIVE));
    }
}
