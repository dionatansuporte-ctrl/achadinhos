package br.ofertasdahora.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Normalização de texto (acentos, minúsculas, palavras), números e dinheiro no padrão brasileiro. */
public final class Texto {
    private Texto() {}

    /** Minúsculas sem acento. */
    public static String fold(String s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
    }

    /** Palavras (letras e dígitos) do texto já normalizado. */
    public static List<String> palavras(String s) {
        List<String> out = new ArrayList<>();
        for (String w : fold(s).split("[^a-z0-9]+")) if (!w.isEmpty()) out.add(w);
        return out;
    }

    /** "R$ 1.299,90". */
    public static String brl(Number n) {
        if (n == null) return "";
        BigDecimal v = new BigDecimal(n.toString()).setScale(2, RoundingMode.HALF_UP);
        String[] p = v.toPlainString().split("\\.");
        String inteiro = p[0].replaceFirst("^-", "");
        StringBuilder sb = new StringBuilder();
        int c = 0;
        for (int i = inteiro.length() - 1; i >= 0; i--) {
            sb.append(inteiro.charAt(i));
            if (++c % 3 == 0 && i > 0) sb.append('.');
        }
        return "R$ " + (v.signum() < 0 ? "-" : "") + sb.reverse() + "," + p[1];
    }

    /** Número vindo do JSON/banco (Double, Integer, String "12.90") ou null. */
    public static Double numero(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) { double d = n.doubleValue(); return Double.isFinite(d) ? d : null; }
        try { double d = Double.parseDouble(String.valueOf(v).trim()); return Double.isFinite(d) ? d : null; }
        catch (NumberFormatException e) { return null; }
    }

    /** Número maior que zero, ou null. */
    public static Double positivo(Object v) {
        Double d = numero(v);
        return d == null || d <= 0 ? null : d;
    }

    /**
     * Preço digitado em português ("5,69", "1.299,90", "199.90"): vírgula é decimal e ponto é milhar;
     * só com ponto, "199.90" é decimal e "1.299" é milhar (mesma regra do painel).
     */
    public static Double precoBr(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return Double.isFinite(n.doubleValue()) ? n.doubleValue() : null;
        String t = String.valueOf(v).replaceAll("[^0-9.,-]", "");
        if (t.isEmpty()) return null;
        boolean soPontoDecimal = !t.contains(",") && t.matches(".*\\.\\d{1,2}$") && t.chars().filter(c -> c == '.').count() == 1;
        String limpo = t.contains(",") ? t.replace(".", "").replace(',', '.') : soPontoDecimal ? t : t.replace(".", "");
        try { double d = Double.parseDouble(limpo); return Double.isFinite(d) ? d : null; }
        catch (NumberFormatException e) { return null; }
    }

    public static int arredonda(double d) { return (int) Math.round(d); }

    public static double duasCasas(double d) { return Math.round(d * 100) / 100.0; }

    public static String str(Object v) { return v == null ? null : String.valueOf(v); }

    public static String corta(String s, int n) { return s == null ? null : s.length() <= n ? s : s.substring(0, n); }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> mapa(Object v) { return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of(); }

    @SuppressWarnings("unchecked")
    public static List<Object> lista(Object v) { return v instanceof List<?> l ? (List<Object>) l : List.of(); }

    public static List<String> listaTexto(Object v) {
        List<String> out = new ArrayList<>();
        for (Object o : lista(v)) if (o != null) out.add(String.valueOf(o));
        return out;
    }

    public static boolean vazio(String s) { return s == null || s.isBlank(); }

    public static List<String> de(String... s) { return Arrays.asList(s); }
}
