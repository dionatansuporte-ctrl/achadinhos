package br.ofertasdahora.telegram;

import br.ofertasdahora.envio.Remetente;
import br.ofertasdahora.util.Texto;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Entrega das ofertas nos canais e grupos do Telegram (Channel.type = TELEGRAM), pela fila. Guarda o id da mensagem. */
@Component
public class RemetenteTelegram implements Remetente {
    private final TelegramBot bot;

    public RemetenteTelegram(TelegramBot bot) { this.bot = bot; }

    @Override
    public String tipo() { return "TELEGRAM"; }

    @Override
    public Map<String, Object> envia(Map<String, Object> canal, Map<String, Object> payload, String jobId) throws Desconectado, Incerto {
        String texto = Texto.str(payload.get("text"));
        try {
            return Map.of("telegram", bot.enviaOferta(String.valueOf(canal.get("destination")), texto == null ? "" : texto, Texto.str(payload.get("imageUrl"))));
        } catch (TelegramBot.SemResposta e) {
            throw new Desconectado(e.getMessage());
        } catch (TelegramBot.SemConfirmacao e) {
            throw new Incerto(e.getMessage());
        } catch (IllegalStateException e) {
            // Limite de envios do Telegram (rajada de ofertas acumuladas): espera e tenta de novo sem gastar tentativa.
            if (String.valueOf(e.getMessage()).contains("esperar um pouco")) throw new Desconectado(e.getMessage());
            throw e;
        }
    }
}
