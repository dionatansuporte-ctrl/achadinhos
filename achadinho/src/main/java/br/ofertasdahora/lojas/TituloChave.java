package br.ofertasdahora.lojas;

import br.ofertasdahora.util.Texto;

import java.util.*;

/**
 * Chave de comparação de títulos: o mesmo produto aparece em vários anúncios (IDs diferentes) com o título
 * igual ou quase. Minúsculas, sem acento, sem pontuação, só palavras com 3+ letras, em ordem alfabética.
 */
public final class TituloChave {
    private static final Set<String> STOP = Set.of("com", "para", "por", "sem", "the", "and", "kit", "original", "promocao", "oferta", "envio", "frete", "gratis", "novo", "nova", "unidade", "unidades", "pcs", "pecas", "peca");
    /** A partir disso, dois títulos são o mesmo modelo (mesmo produto em outro anúncio ou variação). */
    public static final double MESMO_MODELO = 0.6;
    /** A partir disso, dois títulos são o mesmo tipo de produto (a automação evita mandá-los em sequência). */
    public static final double MESMO_TIPO = 0.4;

    private TituloChave() {}

    public static List<String> palavras(String title) {
        TreeSet<String> out = new TreeSet<>();
        for (String w : Texto.palavras(title)) if (w.length() >= 3 && !STOP.contains(w)) out.add(w);
        return new ArrayList<>(out);
    }

    /** Chave exata: títulos com as mesmas palavras dão a mesma chave. Vazio se não tem palavra útil. */
    public static String chave(String title) { return String.join(" ", palavras(title)); }

    /** Índice de Jaccard (0 = nada em comum, 1 = iguais). */
    public static double similaridade(List<String> a, List<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        Set<String> sb = new HashSet<>(b);
        int inter = 0;
        for (String w : a) if (sb.contains(w)) inter++;
        return inter / (double) (a.size() + b.size() - inter);
    }

    /** Primeira palavra útil do título na ordem original (em anúncio brasileiro costuma ser o produto). */
    public static String cabeca(String title) {
        for (String w : Texto.palavras(title)) if (w.length() >= 3 && !STOP.contains(w)) return w;
        return "";
    }

    /** Parte das palavras do título menor que também está no outro: "mesmo tipo", não "mesmo modelo". */
    public static double sobreposicao(List<String> a, List<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        Set<String> sb = new HashSet<>(b);
        int inter = 0;
        for (String w : a) if (sb.contains(w)) inter++;
        return inter / (double) Math.min(a.size(), b.size());
    }
}
