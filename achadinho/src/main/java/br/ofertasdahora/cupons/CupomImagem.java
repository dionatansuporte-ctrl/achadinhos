package br.ofertasdahora.cupons;

import br.ofertasdahora.whatsapp.Midia;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Imagem de cupom do listão (pedido do usuário em 2026-12-10: "deixe a imagem de cupom quando enviar Shopee ou
 * Mercado Livre para destacar"). Desenhada aqui no Java, nas cores da loja: um tíquete branco com "CUPONS", o nome
 * da loja e um selo de %. Não fica na internet: o endereço PREFIXO + loja é só um nome; Midia.baixa reconhece e
 * devolve a imagem gerada, então o envio (WhatsApp, canal, Telegram) trata como qualquer outra foto.
 */
public final class CupomImagem {
    public static final String PREFIXO = "https://cupom.robo/";
    private static final Map<String, byte[]> CACHE = new ConcurrentHashMap<>();

    private CupomImagem() {}

    /** Endereço da imagem da loja, ou null se a loja não tem imagem de cupom (só Shopee e Mercado Livre). */
    public static String url(String marketplace) {
        return "SHOPEE".equals(marketplace) || "MERCADO_LIVRE".equals(marketplace) ? PREFIXO + marketplace + ".jpg" : null;
    }

    public static boolean eh(String url) { return url != null && url.startsWith(PREFIXO); }

    /** JPEG da imagem do endereço (feito uma vez e guardado). */
    public static byte[] jpeg(String url) {
        String loja = url.substring(PREFIXO.length()).replaceFirst("\\.jpg$", "");
        return CACHE.computeIfAbsent(loja, CupomImagem::desenha);
    }

    private static byte[] desenha(String loja) {
        boolean ml = "MERCADO_LIVRE".equals(loja);
        Color fundo1 = ml ? new Color(0xFFE600) : new Color(0xF53D2D);
        Color fundo2 = ml ? new Color(0xF5C400) : new Color(0xFF6633);
        Color forte = ml ? new Color(0x2D3277) : new Color(0xEE4D2D);
        String nome = ml ? "MERCADO LIVRE" : "SHOPEE";
        int W = 1080, H = 600;
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setPaint(new GradientPaint(0, 0, fundo1, W, H, fundo2));
        g.fillRect(0, 0, W, H);

        // Confetes de % ao fundo.
        g.setColor(new Color(255, 255, 255, ml ? 90 : 55));
        g.setFont(new Font("SansSerif", Font.BOLD, 46));
        int[][] conf = {{30, 60}, {980, 70}, {40, 570}, {1000, 575}, {520, 50}, {560, 585}};
        for (int[] c : conf) g.drawString("%", c[0], c[1]);

        // Tíquete branco com recortes nas laterais e picote antes do selo.
        int x = 70, y = 85, w = 940, h = 430, cy = y + h / 2, picote = x + 650;
        g.setColor(new Color(0, 0, 0, 40));
        g.fill(new RoundRectangle2D.Double(x + 6, y + 10, w, h, 44, 44));
        g.setColor(Color.WHITE);
        g.fill(new RoundRectangle2D.Double(x, y, w, h, 44, 44));
        g.setPaint(new GradientPaint(0, 0, fundo1, W, H, fundo2));
        g.fill(new Ellipse2D.Double(x - 38, cy - 38, 76, 76));
        g.fill(new Ellipse2D.Double(x + w - 38, cy - 38, 76, 76));
        g.fill(new Ellipse2D.Double(picote - 26, y - 26, 52, 52));
        g.fill(new Ellipse2D.Double(picote - 26, y + h - 26, 52, 52));
        g.setColor(new Color(0xC9CED8));
        g.setStroke(new BasicStroke(5, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1, new float[]{14, 14}, 0));
        g.drawLine(picote, y + 40, picote, y + h - 40);

        // Lado esquerdo: CUPONS / loja / chamada.
        int esq = x + 70;
        g.setColor(new Color(0x1E2230));
        g.setFont(new Font("SansSerif", Font.BOLD, 34));
        g.drawString("APROVEITE OS", esq, y + 95);
        g.setColor(forte);
        g.setFont(ajusta(g, new Font("SansSerif", Font.BOLD, 138), "CUPONS", 540));
        g.drawString("CUPONS", esq - 6, y + 225);
        g.setColor(ml ? forte : new Color(0x1E2230));
        g.setFont(ajusta(g, new Font("SansSerif", Font.BOLD, 62), nome, 540));
        g.drawString(nome, esq, y + 300);
        // Faixa "Resgate antes que acabe!"
        g.setFont(new Font("SansSerif", Font.BOLD, 30));
        String chamada = "RESGATE ANTES QUE ACABE!";
        FontMetrics fm = g.getFontMetrics();
        int fw = fm.stringWidth(chamada) + 44;
        g.setColor(ml ? forte : new Color(0x1E2230));
        g.fill(new RoundRectangle2D.Double(esq, y + 335, fw, 54, 54, 54));
        g.setColor(ml ? new Color(0xFFE600) : Color.WHITE);
        g.drawString(chamada, esq + 22, y + 335 + 38);

        // Selo de % do lado direito.
        int sx = picote + (x + w - picote) / 2, r = 108;
        g.setColor(forte);
        g.fill(new Ellipse2D.Double(sx - r, cy - r - 20, 2 * r, 2 * r));
        g.setColor(ml ? new Color(0xFFE600) : Color.WHITE);
        g.setFont(new Font("SansSerif", Font.BOLD, 130));
        fm = g.getFontMetrics();
        g.drawString("%", sx - fm.stringWidth("%") / 2, cy - 20 + fm.getAscent() / 2 - 14);
        g.setColor(forte);
        g.setFont(new Font("SansSerif", Font.BOLD, 46));
        fm = g.getFontMetrics();
        g.drawString("OFF", sx - fm.stringWidth("OFF") / 2, cy + r + 50);
        g.dispose();
        try {
            return Midia.jpeg(img, 0.9f);
        } catch (Exception e) {
            throw new IllegalStateException("não consegui gerar a imagem do cupom: " + e.getMessage(), e);
        }
    }

    /** Diminui a fonte até o texto caber na largura. */
    private static Font ajusta(Graphics2D g, Font f, String texto, int largura) {
        while (f.getSize() > 20 && g.getFontMetrics(f).stringWidth(texto) > largura) f = f.deriveFont((float) f.getSize() - 2);
        return f;
    }
}
