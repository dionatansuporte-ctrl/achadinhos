package br.ofertasdahora.whatsapp;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Fotos das ofertas: baixa a imagem do produto (só de endereço da internet) e gera a miniatura do cartão.
 * Segurança: link para endereço interno (o próprio PC, a rede da empresa) é recusado, para um link malicioso
 * (cupom importado do Telegram, por exemplo) não fazer o robô abrir páginas internas.
 */
public final class Midia {
    private static final long MAX_BYTES = 8L * 1024 * 1024;
    // Sem seguir redirecionamento sozinho: cada salto é conferido (um site público podia redirecionar para a rede interna).
    private static final HttpClient CLIENTE = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final int MAX_SALTOS = 5;

    private Midia() {}

    public record Imagem(byte[] bytes, String mime) {}

    /** O endereço é da internet? (http/https e IP público). */
    public static void exigePublico(String url) {
        URI u = URI.create(url);
        String sch = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        if (!sch.equals("http") && !sch.equals("https")) throw new IllegalArgumentException("Link com protocolo não permitido.");
        String host = u.getHost();
        if (host == null) throw new IllegalArgumentException("Link sem endereço.");
        try {
            for (InetAddress a : InetAddress.getAllByName(host.replaceAll("^\\[|\\]$", ""))) {
                if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress()
                        || a.getHostAddress().startsWith("100.64.") || a.getHostAddress().toLowerCase().startsWith("fc") || a.getHostAddress().toLowerCase().startsWith("fd")) {
                    throw new IllegalArgumentException("Link aponta para um endereço interno; bloqueado por segurança.");
                }
            }
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("Endereço não encontrado: " + host);
        }
    }

    /** Baixa a imagem (até 8 MB). */
    public static Imagem baixa(String url) throws IOException {
        // Imagem de cupom do listão: desenhada aqui mesmo, não vem da internet.
        if (br.ofertasdahora.cupons.CupomImagem.eh(url)) return new Imagem(br.ofertasdahora.cupons.CupomImagem.jpeg(url), "image/jpeg");
        try {
            String atual = url;
            HttpResponse<InputStream> r = null;
            for (int salto = 0; salto <= MAX_SALTOS; salto++) {
                exigePublico(atual); // cada endereço (inclusive os de redirecionamento) tem de ser da internet
                r = CLIENTE.send(HttpRequest.newBuilder(URI.create(atual)).timeout(Duration.ofSeconds(20))
                        .header("user-agent", "Mozilla/5.0").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                if (r.statusCode() / 100 != 3) break;
                String next = r.headers().firstValue("location").orElse(null);
                try (InputStream ignorado = r.body()) { /* descarta o corpo do redirecionamento */ }
                if (next == null) throw new IOException("redirecionamento sem destino");
                atual = URI.create(atual).resolve(next).toString();
                if (salto == MAX_SALTOS) throw new IOException("redirecionamentos demais");
            }
            if (r.statusCode() / 100 != 2) throw new IOException("a foto não baixou (HTTP " + r.statusCode() + ")");
            byte[] data;
            try (InputStream in = r.body()) { data = in.readNBytes((int) MAX_BYTES + 1); }
            if (data.length > MAX_BYTES) throw new IOException("a foto é grande demais");
            String mime = r.headers().firstValue("content-type").orElse("image/jpeg").split(";")[0].trim();
            if (!mime.startsWith("image/")) mime = "image/jpeg";
            return new Imagem(data, mime);
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrompido");
        }
    }

    /** JPEG reduzido (lado maior = `lado`), para a miniatura do cartão. */
    public static byte[] miniatura(byte[] imagem, int lado) throws IOException {
        BufferedImage src = ImageIO.read(new ByteArrayInputStream(imagem));
        if (src == null) throw new IOException("formato de imagem não reconhecido");
        double esc = Math.min(1.0, lado / (double) Math.max(src.getWidth(), src.getHeight()));
        int w = Math.max(1, (int) Math.round(src.getWidth() * esc)), h = Math.max(1, (int) Math.round(src.getHeight() * esc));
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(dst, "jpg", out);
        return out.toByteArray();
    }

    /** JPEG com a qualidade escolhida (0 a 1); o padrão do Java é 0,75. */
    public static byte[] jpeg(BufferedImage img, float qualidade) throws IOException {
        javax.imageio.ImageWriter w = ImageIO.getImageWritersByFormatName("jpg").next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (javax.imageio.stream.ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            w.setOutput(ios);
            javax.imageio.ImageWriteParam p = w.getDefaultWriteParam();
            p.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(qualidade);
            w.write(null, new javax.imageio.IIOImage(img, null, null), p);
        } finally { w.dispose(); }
        return out.toByteArray();
    }

    /** Converte qualquer imagem para JPEG (o WhatsApp lida melhor com JPEG; webp da Shopee às vezes falha). */
    public static Imagem comoJpeg(Imagem img) {
        if ("image/jpeg".equals(img.mime())) return img;
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(img.bytes()));
            if (src == null) return img;
            BufferedImage dst = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = dst.createGraphics();
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, src.getWidth(), src.getHeight());
            g.drawImage(src, 0, 0, null);
            g.dispose();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(dst, "jpg", out);
            return new Imagem(out.toByteArray(), "image/jpeg");
        } catch (IOException e) {
            return img;
        }
    }
}
