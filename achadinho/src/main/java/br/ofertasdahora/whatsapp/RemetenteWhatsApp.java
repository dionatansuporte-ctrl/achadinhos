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
            // Cartão com link (miniatura da foto na prévia) no lugar da foto com legenda.
            if (!card.isEmpty() && card.get("url") != null) wa.enviaCartao(jid, text == null ? "" : text, card, null);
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
