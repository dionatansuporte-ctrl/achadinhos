package br.ofertasdahora.ofertas;

import br.ofertasdahora.util.Texto;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Texto da oferta a partir do modelo. Variáveis: {{title}} {{price}} {{oldPrice}} {{fromTo}} {{discount}}
 * {{discountPercent}} {{coupon}} {{store}} {{affiliateUrl}}. Formatação do WhatsApp: *negrito*, ~riscado~.
 * Linha cuja variável ficou vazia (sem cupom, sem desconto...) é removida inteira.
 */
public final class Modelo {
    private static final Pattern VAR = Pattern.compile("\\{\\{\\s*(\\w+)\\s*\\}\\}");
    private Modelo() {}

    public static class Produto {
        public String title, couponText, affiliateUrl, marketplace;
        public Double price, oldPrice;
        public Integer discountPercent;
    }

    public static String loja(String marketplace) {
        return "MERCADO_LIVRE".equals(marketplace) ? "Mercado Livre" : "SHOPEE".equals(marketplace) ? "Shopee" : "AMAZON".equals(marketplace) ? "Amazon" : "";
    }

    private static int desconto(Produto p) {
        if (p.discountPercent != null && p.discountPercent > 0) return p.discountPercent;
        if (p.oldPrice != null && p.price != null && p.oldPrice > p.price) return (int) Math.round((1 - p.price / p.oldPrice) * 100);
        return 0;
    }

    public static String renderiza(String template, Produto p) {
        int pct = desconto(p);
        String discount = pct > 0 ? pct + "% OFF" : "";
        String fromTo = p.price != null
                ? (p.oldPrice != null && p.oldPrice > p.price ? "De ~" + Texto.brl(p.oldPrice) + "~ por *" + Texto.brl(p.price) + "*" : "Por *" + Texto.brl(p.price) + "*")
                : "";
        Map<String, String> vars = new HashMap<>();
        vars.put("title", p.title == null ? "" : p.title);
        vars.put("price", p.price != null ? Texto.brl(p.price) : "");
        vars.put("oldPrice", p.oldPrice != null ? Texto.brl(p.oldPrice) : "");
        vars.put("fromTo", fromTo);
        vars.put("dePor", fromTo);
        vars.put("discount", discount);
        vars.put("discountPercent", pct > 0 ? pct + "%" : "");
        vars.put("coupon", p.couponText == null ? "" : p.couponText);
        vars.put("store", loja(p.marketplace));
        vars.put("affiliateUrl", p.affiliateUrl == null ? "" : p.affiliateUrl);
        return preenche(template, vars);
    }

    /** Cartão de pré-visualização do link: título e linha curta "R$ 89,90 · 55% OFF". */
    public static Map<String, Object> cartao(Produto p, String imageUrl) {
        List<String> parts = new ArrayList<>();
        if (p.price != null) parts.add(Texto.brl(p.price));
        int pct = desconto(p);
        if (pct > 0) parts.add(pct + "% OFF");
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("url", p.affiliateUrl);
        c.put("title", Texto.corta(p.title == null ? "" : p.title, 120));
        c.put("description", String.join(" · ", parts));
        if (imageUrl != null && !imageUrl.isBlank()) c.put("imageUrl", imageUrl);
        return c;
    }

    public static String preenche(String template, Map<String, String> vars) {
        String t = (template == null ? "" : template).replace("\\n", "\n");
        List<String> out = new ArrayList<>();
        for (String line : t.split("\n", -1)) {
            Matcher m = VAR.matcher(line);
            boolean vazia = false;
            while (m.find()) if (vars.getOrDefault(m.group(1), "").isBlank()) { vazia = true; break; }
            if (vazia) continue;
            String filled = VAR.matcher(line).replaceAll(mr -> Matcher.quoteReplacement(vars.getOrDefault(mr.group(1), "")));
            // Linha que virou só enfeite ("🏷️ ") ou só rótulo ("De: ").
            if (!filled.isBlank() && filled.matches("^\\s*[^\\p{L}\\p{N}]*\\s*$")) continue;
            if (filled.matches("^[^\\p{L}\\p{N}]*\\s*[\\p{L} ]{1,12}:\\s*$")) continue;
            out.add(filled);
        }
        return String.join("\n", out).replaceAll("\n{3,}", "\n\n").strip();
    }

    public static String padrao() {
        return String.join("\n", "🔥 *OFERTA DO DIA!*", "", "🛍️ *{{title}}*", "", "💰 *DE* ~{{oldPrice}}~", "🔥 *POR APENAS {{price}}*", "",
                "🏷️ *{{discountPercent}} DE DESCONTO*", "🎟️ *Cupom: {{coupon}}*", "", "🛒 *COMPRAR AGORA:*", "{{affiliateUrl}}", "",
                "⚠️ As promoções são por tempo limitado e podem mudar a qualquer momento.");
    }

    /** Modelo do formato cartão: nome e foto já vão no cartão, o texto fica com preço, desconto, cupom e link. */
    public static String padraoCartao() {
        return String.join("\n", "🔥 *Oferta do dia*", "💰 {{fromTo}}", "🏷️ {{discount}}", "🎟️ Cupom *{{coupon}}*", "🛒 *Comprar: {{store}}* 👇", "{{affiliateUrl}}", "",
                "⚠️ As promoções são por tempo limitado e podem mudar a qualquer momento.");
    }
}
