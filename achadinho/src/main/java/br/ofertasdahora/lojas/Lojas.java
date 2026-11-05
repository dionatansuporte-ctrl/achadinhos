package br.ofertasdahora.lojas;

import java.util.List;

/** As lojas que o sistema conhece, na ordem em que aparecem para o usuário e nas opções numeradas do robô. */
public final class Lojas {
    public static final List<String> LISTA = List.of("SHOPEE", "MERCADO_LIVRE", "AMAZON");
    private Lojas() {}

    public static boolean valida(Object m) { return m != null && LISTA.contains(String.valueOf(m)); }

    public static String nome(String m) {
        return switch (m == null ? "" : m) {
            case "MERCADO_LIVRE" -> "Mercado Livre";
            case "AMAZON" -> "Amazon";
            default -> "Shopee";
        };
    }

    public static String icone(String m) {
        return switch (m == null ? "" : m) {
            case "MERCADO_LIVRE" -> "🟡";
            case "AMAZON" -> "📦";
            default -> "🛍️";
        };
    }

    /** "na Shopee", "no Mercado Livre", "na Amazon". */
    public static String na(String m) { return "MERCADO_LIVRE".equals(m) ? "no Mercado Livre" : "na " + nome(m); }

    /** "da Shopee", "do Mercado Livre", "da Amazon". */
    public static String da(String m) { return "MERCADO_LIVRE".equals(m) ? "do Mercado Livre" : "da " + nome(m); }
}
