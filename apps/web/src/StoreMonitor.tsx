import React, { useEffect, useRef, useState } from 'react';
import { Activity, AlertTriangle, Bell, BellOff, CheckCircle2, ChevronDown, ChevronUp, Check, MessageCircle, Moon, PauseCircle, Pencil, Phone, Plus, RotateCcw, Send, X, XCircle } from 'lucide-react';
import { api } from './api';

/**
 * Monitor de envios por loja (pedido do usuário em 2026-12-09): mostra se Mercado Livre, Shopee e Amazon estão
 * mandando ofertas, avisa quando uma para (faixa vermelha, aviso do Windows com o painel aberto e e-mail do
 * servidor, se houver SMTP) e, havendo erro, mostra o registro dos erros daquela loja.
 */

export type Store = {
  marketplace: string; name: string; status: 'ok' | 'warn' | 'error' | 'sleep' | 'idle'; title: string;
  details: string[]; lastSentAt: string | null; sent24h: number; failed24h: number; pending: number; automations: number;
  errors: { at: string; kind: string; level?: 'error' | 'info'; automation?: string; channel?: string | null; message: string }[];
};

const desde = (iso: string | null) => {
  if (!iso) return 'nunca';
  const min = Math.max(0, Math.round((Date.now() - new Date(iso).getTime()) / 60000));
  if (min < 1) return 'agora';
  if (min < 60) return `há ${min} min`;
  const h = Math.floor(min / 60), m = min % 60;
  if (h < 6 && m > 0) return `há ${h} h ${m} min`;
  return h < 48 ? `há ${h} h` : `há ${Math.floor(h / 24)} dias`;
};
const hora = (iso: string) => new Date(iso).toLocaleString('pt-BR', { day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit' });

const ICONE = { ok: CheckCircle2, warn: AlertTriangle, error: XCircle, sleep: Moon, idle: PauseCircle };
const ROTULO = { ok: 'Enviando', warn: 'Atenção', error: 'Parado', sleep: 'Fora do horário', idle: 'Sem automação' };

export default function StoreMonitor({ onChange }: { onChange?: (stores: Store[]) => void }) {
  const [stores, setStores] = useState<Store[] | null>(null);
  const [falhou, setFalhou] = useState(false);
  const [email, setEmail] = useState(false);
  // Avisos no WhatsApp (2026-12-09): número salvo no servidor; o vigia manda mensagem quando a loja para e volta.
  const [zap, setZap] = useState<string | null>(null);
  const [zapEdit, setZapEdit] = useState<string | null>(null);
  const [zapMsg, setZapMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const [zapSalvando, setZapSalvando] = useState(false);
  const [zapTestando, setZapTestando] = useState(false);
  const [zerado, setZerado] = useState<string | null>(null);
  const [zerando, setZerando] = useState(false);
  const [aberto, setAberto] = useState<Record<string, boolean>>({});
  const [perm, setPerm] = useState(typeof Notification === 'undefined' ? 'denied' : Notification.permission);
  const antes = useRef<Record<string, string>>({});

  useEffect(() => {
    let vivo = true;
    const carrega = () => api.get('/api/dashboard/stores').then(r => {
      if (!vivo) return;
      const lista: Store[] = r.data.stores || [];
      // Aviso do Windows só na virada para "Parado" (não a cada minuto) e só depois da 1ª leitura.
      for (const s of lista) {
        const ant = antes.current[s.marketplace];
        if (ant !== undefined && ant !== 'error' && s.status === 'error' && typeof Notification !== 'undefined' && Notification.permission === 'granted')
          new Notification(`${s.name} sem enviar ofertas`, { body: s.title + (s.details[0] ? '\n' + s.details[0] : ''), tag: 'loja-' + s.marketplace });
        antes.current[s.marketplace] = s.status;
      }
      setStores(lista); setEmail(!!r.data.emailAlerts); setZap(r.data.whatsappAlert || null); setZerado(r.data.resetAt || null); setFalhou(false); onChange?.(lista);
    }).catch(() => vivo && setFalhou(true));
    carrega();
    const t = setInterval(carrega, 60_000);
    return () => { vivo = false; clearInterval(t); };
  }, []);

  const pedirAviso = () => Notification.requestPermission().then(setPerm);
  // Zerar: falhas, erros e tempo sem envio passam a contar de agora. Nada é apagado do Histórico.
  const zerar = () => {
    if (!confirm('Zerar o monitor? Falhas e erros passam a contar a partir de agora (o Histórico continua guardado).')) return;
    setZerando(true);
    api.post('/api/dashboard/stores/reset').then(r => {
      const lista: Store[] = r.data.stores || [];
      for (const s of lista) antes.current[s.marketplace] = s.status;
      setStores(lista); setZerado(r.data.resetAt || null); setAberto({}); onChange?.(lista);
    }).catch(() => alert('Não consegui zerar agora. Tente de novo em instantes.')).finally(() => setZerando(false));
  };
  const salvarZap = (phone: string) => {
    setZapSalvando(true); setZapMsg(null);
    api.post('/api/dashboard/stores/whatsapp', { phone }).then(r => {
      setZap(r.data.whatsappAlert || null); setZapEdit(null);
      setZapMsg({ ok: !String(r.data.message || '').includes('não saiu'), text: r.data.message || 'Salvo.' });
    }).catch(e => setZapMsg({ ok: false, text: e?.response?.data?.message || e?.response?.data?.error || 'Não consegui salvar agora. Tente de novo em instantes.' }))
      .finally(() => setZapSalvando(false));
  };
  // Botão "Testar" (pedido do usuário em 2026-12-09): manda um aviso de teste para o número salvo.
  const testarZap = () => {
    setZapTestando(true); setZapMsg(null);
    api.post('/api/dashboard/stores/whatsapp/test').then(r => {
      setZap(r.data.whatsappAlert || null);
      setZapMsg({ ok: true, text: (r.data.correctedTo ? `Ajustei o número para o formato que o WhatsApp usa (${mostraNumero(r.data.correctedTo)}). ` : '') + (r.data.message || 'Mensagem de teste enviada.') });
    }).catch(e => setZapMsg({ ok: false, text: e?.response?.data?.message || e?.response?.data?.error || 'Não consegui mandar o teste agora. Tente de novo em instantes.' }))
      .finally(() => setZapTestando(false));
  };
  const mostraNumero = (d: string) => {
    const m = d.match(/^55(\d{2})(\d{4,5})(\d{4})$/);
    return m ? `(${m[1]}) ${m[2]}-${m[3]}` : d;
  };
  const problemas = (stores || []).filter(s => s.status === 'error');

  return <div className="dash-card store-monitor">
    <div className="dash-head"><Activity size={22} /><b>Monitor de Envios por Loja</b>
      {typeof Notification !== 'undefined' && (perm === 'granted'
        ? <span className="sm-bell" title="Você recebe um aviso no computador quando uma loja parar"><Bell size={18} /> Avisos ligados</span>
        : perm !== 'denied' && <button className="sm-bell" onClick={pedirAviso}><BellOff size={18} /> Ligar avisos</button>)}
      <button className="sm-bell" onClick={zerar} disabled={zerando} title="Falhas e erros passam a contar a partir de agora"><RotateCcw size={18} /> {zerando ? 'Zerando...' : 'Zerar'}</button>
    </div>
    <div className={`sm-zap ${zap ? 'sm-zap-on' : ''}`}>
      <span className="sm-zap-ico"><MessageCircle size={20} /></span>
      {zapEdit === null
        ? <>
            <div className="sm-zap-txt">
              {zap ? <><b>Avisos no WhatsApp ligados</b><span>Enviando só para o <strong>grupo de avisos</strong> (grupo do robô com "Avisos" no nome)</span></>
                : <><b>Avisos no WhatsApp</b><span>Crie um grupo com "Avisos" no nome, coloque o número do robô e ligue aqui.</span></>}
            </div>
            <div className="sm-zap-btns">
              {zap
                ? <>
                    <button className="sm-zap-test" disabled={zapTestando || zapSalvando} onClick={testarZap}><Send size={15} /> {zapTestando ? 'Enviando...' : 'Testar'}</button>
                    <button className="outline" onClick={() => { setZapEdit(mostraNumero(zap)); setZapMsg(null); }}><Pencil size={14} /> Trocar</button>
                    <button className="outline sm-zap-off" disabled={zapSalvando} onClick={() => confirm('Parar de receber os avisos no WhatsApp?') && salvarZap('')}><X size={14} /> Desligar</button>
                  </>
                : <button className="sm-zap-test" onClick={() => { setZapEdit(''); setZapMsg(null); }}><Plus size={16} /> Cadastrar número</button>}
            </div>
          </>
        : <form onSubmit={e => { e.preventDefault(); salvarZap(zapEdit); }}>
            <div className="sm-zap-txt"><b>Seu WhatsApp</b><span>Só para ligar os avisos: as mensagens vão para o grupo com "Avisos" no nome, nunca para o número.</span></div>
            <div className="sm-zap-field">
              <Phone size={16} />
              <input value={zapEdit} onChange={e => setZapEdit(e.target.value)} placeholder="(44) 99999-8888" inputMode="tel" aria-label="Seu WhatsApp para os avisos" autoFocus />
            </div>
            <div className="sm-zap-btns">
              <button className="sm-zap-test" disabled={zapSalvando || !zapEdit.trim()}><Check size={16} /> {zapSalvando ? 'Conferindo...' : 'Salvar e testar'}</button>
              <button type="button" className="outline" onClick={() => setZapEdit(null)}>Cancelar</button>
            </div>
          </form>}
      {zapMsg && <div className={`sm-zap-msg ${zapMsg.ok ? 'sm-zap-ok' : 'sm-zap-err'}`}>{zapMsg.ok ? <CheckCircle2 size={16} /> : <AlertTriangle size={16} />} {zapMsg.text}</div>}
    </div>
    {zerado && <div className="sm-since">Contando desde {new Date(zerado).toLocaleString('pt-BR', { day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit' })}, quando você zerou.</div>}
    <div className="dash-body">
      {problemas.length > 0 && <div className="sm-alert" role="alert"><XCircle size={22} /><div>
        <b>{problemas.map(s => s.name).join(' e ')} {problemas.length === 1 ? 'parou' : 'pararam'} de enviar ofertas.</b>
        <small>Veja o motivo e o registro dos erros abaixo.{email ? ' Também mandei um e-mail para você.' : ''}</small></div></div>}
      {!stores ? <p className="hint" style={{ margin: 0 }}>{falhou ? 'Não consegui carregar o monitor agora.' : 'Carregando...'}</p>
        : stores.length === 0 ? <p className="hint" style={{ margin: 0 }}>Nenhuma automação ativa ainda. Quando você ligar uma, a situação de cada loja aparece aqui.</p>
        : <div className="sm-list">{stores.map(s => {
          const Ic = ICONE[s.status] || CheckCircle2;
          const temLog = s.errors && s.errors.length > 0;
          const ver = aberto[s.marketplace] ?? s.status === 'error';
          return <div key={s.marketplace} className={`sm-store sm-${s.status}`}>
            <div className="sm-row">
              <span className="sm-icon"><Ic size={24} /></span>
              <div className="sm-info">
                <div className="sm-name"><b>{s.name}</b><span className="sm-pill">{ROTULO[s.status]}</span></div>
                <div className="sm-title">{s.title}</div>
                <small>Último envio {desde(s.lastSentAt)} · 24 h: {s.sent24h} {s.sent24h === 1 ? 'enviada' : 'enviadas'}{s.failed24h > 0 ? `, ${s.failed24h} com falha` : ''}{s.pending > 0 ? ` · ${s.pending} na fila` : ''}</small>
                {s.details.map((d, i) => <div key={i} className="sm-detail">{d}</div>)}
              </div>
              {temLog && <button className="outline sm-toggle" onClick={() => setAberto(a => ({ ...a, [s.marketplace]: !ver }))} aria-expanded={ver}>
                {ver ? <ChevronUp size={17} /> : <ChevronDown size={17} />} {ver ? 'Esconder log' : (() => {
                  const n = s.errors.filter(e => e.level !== 'info').length;
                  return n > 0 ? `Ver log (${n} ${n === 1 ? 'erro' : 'erros'})` : 'Ver log';
                })()}</button>}
            </div>
            {temLog && ver && <div className="sm-log" role="log" aria-label={`Registro ${s.name}: erros das últimas 24 horas e atividade das últimas 3 horas`}>
              {s.errors.map((e, i) => <div key={i} className={`sm-log-line ${e.level === 'info' ? 'sm-log-info' : ''}`}>
                <span className="sm-log-time">{hora(e.at)}</span>
                <span className="sm-log-kind">{e.kind}</span>
                <span className="sm-log-msg">{e.message}{(e.automation || e.channel) && <em> — {[e.automation, e.channel].filter(Boolean).join(' → ')}</em>}</span>
              </div>)}
            </div>}
          </div>;
        })}</div>}
    </div>
  </div>;
}
