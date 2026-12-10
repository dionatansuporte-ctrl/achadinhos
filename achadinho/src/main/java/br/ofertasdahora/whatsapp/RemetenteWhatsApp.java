package br.ofertasdahora.whatsapp;

import br.ofertasdahora.envio.Remetente;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Entrega das ofertas nos grupos e canais do WhatsApp (Channel.type = WHATSAPP_GROUP), pela fila. */
@Component
public class RemetenteWhatsApp implements Remetente {
    private final WhatsApp wa;

    public RemetenteWhatsApp(WhatsApp wa) { this.wa = wa; }

    @Override
    public String tipo() { return "WHATSAPP_GROUP"; }

    @Override
    public Map<String, Object> envia(Map<String, Object> canal, Map<String, Object> payload, String jobId) throws Desconectado, Incerto {
        String jid = String.valueOf(canal.get("destination"));
        String text = Texto.str(payload.get("text"));
        Map<String, Object> card = Texto.mapa(payload.get("card"));
        try {
            String img = Texto.str(payload.get("imageUrl"));
            if (img == null) img = Texto.str(card.get("imageUrl"));
            boolean grupoComFoto = jid.endsWith("@g.us") && img != null;
            // Grupos (pedido do usuário em 2026-12-10): oferta no estilo link com a imagem GRANDE em cima do texto
            // (o segundo teste no grupo 6 apareceu no celular e ele aprovou: "ficou top"). Se a imagem grande não
            // subir, o cartão sai com a foto pequena ao lado. "imagemGrande": false no payload força a pequena;
            // job com "estiloLink" usa o formato em qualquer destino.
            // "fotoGrande" (listão de cupons com a imagem de cupom): foto grande com o texto na legenda, para destacar.
            if (img != null && Boolean.TRUE.equals(payload.get("fotoGrande"))) wa.enviaTexto(jid, text == null ? "" : text, img, null);
            else if (grupoComFoto || Boolean.TRUE.equals(payload.get("estiloLink")))
                wa.enviaCartaoLink(jid, text == null ? "" : text, card, img, !Boolean.FALSE.equals(payload.get("imagemGrande")), null);
            // Cartão com link (miniatura da foto na prévia) no lugar da foto com legenda.
            else if (!card.isEmpty() && card.get("url") != null) wa.enviaCartao(jid, text == null ? "" : text, card, null);
            else wa.enviaTexto(jid, text == null ? "" : text, Texto.str(payload.get("imageUrl")), null);
            return Map.of();
        } catch (WaSessao.NaoConectado e) {
            throw new Desconectado(e.getMessage());
        } catch (WhatsApp.SemConfirmacao e) {
            throw new Incerto("O WhatsApp demorou a confirmar o envio; para não repetir a oferta no grupo, não tentei de novo.");
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage() == null ? "Falha ao enviar para o grupo." : e.getMessage(), e);
        }
    }
}
