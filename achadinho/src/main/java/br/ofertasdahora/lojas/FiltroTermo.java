package br.ofertasdahora.lojas;

import br.ofertasdahora.util.Texto;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Filtro de relevância das automações: a busca das lojas é frouxa e trazia triciclo e isca de barata numa
 * automação de Eletrônicos. Duas regras por termo: item de criança só passa se o termo (ou a automação) é
 * infantil; o título precisa ter a palavra principal do termo (plural, sinônimos e alternativas aceitos).
 * Nome de categoria ("Moda Feminina", "Cozinha") não conta; se a regra derrubaria metade ou mais, é ignorada.
 */
public final class FiltroTermo {
    private static final Pattern KID = Pattern.compile("\\b(brinquedos?|infantil|infantis|bebes?|crianca|criancas|kids?|menin[oa]s?|educativ[oa]s?|maternidade|fraldas?|flaudas?|huggies|pampers)\\b");
    private static final Set<String> STOP = Set.of("de", "do", "da", "dos", "das", "e", "ou", "com", "para", "pra", "em", "no", "na", "o", "a", "os", "as", "kit", "kits", "novo", "nova", "outros", "acessorios", "acessorio");
    private static final Set<String> GENERICAS = Set.of("moda", "cozinha", "beleza", "casa", "decoracao", "fitness", "esporte", "pet", "saude", "variedade", "utilidade", "papelaria", "informatica", "automotivo", "veiculo", "eletrodomestico", "hobby", "hobbie", "lazer", "presente");
    private static final Map<String, List<String>> SINONIMOS = Map.ofEntries(
            Map.entry("celular", List.of("smartphone", "iphone", "galaxy", "redmi", "xiaomi", "motorola", "poco", "telefone")),
            Map.entry("telefone", List.of("celular", "smartphone")),
            Map.entry("tv", List.of("televis", "smart tv", "smarttv")),
            Map.entry("televisor", List.of("tv", "televis")),
            Map.entry("video", List.of("videogame", "console", "game")),
            Map.entry("game", List.of("console", "videogame", "jogo", "controle", "joystick", "gamer")),
            Map.entry("camera", List.of("cam", "webcam", "filmadora")),
            Map.entry("relogio", List.of("smartwatch", "watch")),
            Map.entry("fone", List.of("headphone", "headset", "earbud", "tws", "airpods", "ouvido")),
            Map.entry("computador", List.of("pc", "desktop", "cpu")),
            Map.entry("notebook", List.of("laptop", "chromebook", "macbook")),
            Map.entry("eletronico", List.of("eletron")),
            Map.entry("impressora", List.of("impress")),
            Map.entry("monitor", List.of("tela", "display")));

    private FiltroTermo() {}

    static boolean infantil(String s) { return KID.matcher(Texto.fold(s)).find(); }

    /** "celulares" -> "celular", "monitores" -> "monitor", "drones" -> "drone". */
    static String raiz(String w) {
        if (w.length() > 5 && w.matches(".*(ores|ares)$")) return w.substring(0, w.length() - 2);
        if (w.length() > 4 && w.endsWith("oes")) return w.substring(0, w.length() - 3);
        if (w.length() > 3 && w.endsWith("s")) return w.substring(0, w.length() - 1);
        return w;
    }

    /** Palavras principais do termo: a primeira que não é enfeite em cada alternativa ("Facas e Canivetes" -> faca, canivete). */
    static List<String> cabecas(String term) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String part : Texto.fold(term).split(",|\\s+e\\s+|\\s*/\\s*")) {
            for (String w0 : Texto.palavras(part)) {
                String w = raiz(w0);
                if (w.length() >= 2 && !STOP.contains(w) && !GENERICAS.contains(w) && !w.matches("\\d+")) { out.add(w); break; }
            }
        }
        return new ArrayList<>(out);
    }

    static boolean tituloTem(String title, String head) {
        String t = Texto.fold(title);
        String root = head.length() > 6 ? head.substring(0, head.length() - 1) : head;
        List<String> formas = new ArrayList<>();
        formas.add(root);
        formas.addAll(SINONIMOS.getOrDefault(head, List.of()));
        // Forma curta (cam, som, tv, pc) só vale como palavra inteira, com plural: senão "cam" pegava "Camisa".
        for (String f : formas) {
            String fim = f.length() <= 3 ? "s?(?![a-z0-9])" : "";
            if (Pattern.compile("(^|[^a-z0-9])" + Pattern.quote(f).replace(" ", "\\E[\\s-]*\\Q") + fim).matcher(t).find()) return true;
        }
        return false;
    }

    /** A automação é infantil? (muitos termos de criança). */
    public static boolean temaInfantil(List<String> terms) {
        if (terms.isEmpty()) return false;
        long n = terms.stream().filter(FiltroTermo::infantil).count();
        return n / (double) terms.size() >= 0.25;
    }

    public static List<Oferta> filtra(String term, List<Oferta> offers, boolean kidOk) {
        if (term == null || term.isBlank() || offers.isEmpty()) return offers;
        boolean kidAllowed = kidOk || infantil(term);
        List<Oferta> base = kidAllowed ? offers : offers.stream().filter(o -> !infantil(o.title)).toList();
        List<String> heads = cabecas(term);
        if (heads.isEmpty()) return base;
        List<Oferta> matched = base.stream().filter(o -> heads.stream().anyMatch(h -> tituloTem(o.title, h))).toList();
        return matched.size() * 2 >= base.size() ? matched : base;
    }

    /** O título é do tema da automação? (combina com ao menos um termo, pelo filtro estrito). Sem termos, tudo é. */
    public static boolean doTema(String title, List<String> terms, boolean kidOk) {
        if (terms.isEmpty()) return true;
        if (title == null || title.isBlank()) return false;
        Oferta o = new Oferta();
        o.title = title;
        List<Oferta> um = List.of(o);
        for (String t : terms) if (!combina(t, um, kidOk).isEmpty()) return true;
        return false;
    }

    /**
     * Versão estrita para listas que não vieram de busca pelo termo (vitrine de afiliados do Mercado Livre, a mesma
     * para todas as automações): só passa o que tem a palavra principal do termo, nunca "tudo". Termo vazio ou só
     * com palavras genéricas não confirma nada e devolve vazio (a vitrine mandava bermuda no grupo de Pesca).
     */
    public static List<Oferta> combina(String term, List<Oferta> offers, boolean kidOk) {
        if (term == null || term.isBlank() || offers.isEmpty()) return List.of();
        List<String> heads = cabecas(term);
        if (heads.isEmpty()) return List.of();
        boolean kidAllowed = kidOk || infantil(term);
        return offers.stream()
                .filter(o -> kidAllowed || !infantil(o.title))
                .filter(o -> heads.stream().anyMatch(h -> tituloTem(o.title, h)))
                .toList();
    }
}
