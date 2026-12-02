package com.trading.marketdata.feed.eodhd;

/**
 * 티커 표기 변환. 내부는 점 표기(BRK.B), EODHD는 하이픈 + 거래소 접미사(BRK-B.US).
 */
public final class EodhdSymbols {
    private EodhdSymbols() {}

    public static String toEodhd(String symbol) {
        return symbol.trim().toUpperCase().replace('.', '-') + ".US";
    }

    /** 일괄 응답의 code(접미사 없음, 예: BRK-B)를 내부 표기로. */
    public static String fromEodhdCode(String code) {
        String c = code.trim().toUpperCase();
        if (c.endsWith(".US")) c = c.substring(0, c.length() - 3);
        return c.replace('-', '.');
    }
}
