import React, { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { UsersRound, TrendingUp, Send, CheckCircle2, BarChart3, Zap, Play, Plus, UserPlus, Settings, ShoppingCart, Percent, ChevronRight, Wifi, WifiOff, AlertTriangle } from 'lucide-react';
import { api } from './api';
import GroupGrowth from './GroupGrowth';
import StoreMonitor, { Store } from './StoreMonitor';

/**
 * Tela inicial (2026-12-08, modelo enviado pelo usuário): boas-vindas, quatro números, envios dos últimos
 * 7 dias, ações rápidas e a situação do sistema. Todos os números vêm do sistema; nada é enfeite.
 */

const num = (n: number) => n.toLocaleString('pt-BR');
const DIAS = ['Dom', 'Seg', 'Ter', 'Qua', 'Qui', 'Sex', 'Sáb'];
const diaDe = (iso: string) => new Date(iso + 'T12:00:00');

/** Topo do eixo: um número redondo acima do maior valor, em 3 ou 4 degraus. */
function escala(maior: number) {
  const m = Math.max(maior, 3);
  const bruto = m / 3;
  const p = Math.pow(10, Math.floor(Math.log10(bruto)));
  const passo = [1, 2, 5, 10].map(k => k * p).find(k => k >= bruto)!;
  return { passo, topo: passo * Math.ceil(m / passo) };
}
const curto = (n: number) => n >= 1000 ? (n / 1000).toLocaleString('pt-BR', { maximumFractionDigits: 1 }) + ' mil' : String(n);

function WeekChart({ data }: { data: { day: string; sent: number }[] }) {
  const [hover, setHover] = useState<number | null>(null);
  const W = 560, H = 250, L = 52, R = 18, T = 14, B = 32;
  const { passo, topo } = escala(Math.max(...data.map(d => d.sent)));
  const x = (i: number) => L + (W - L - R) * (data.length === 1 ? 0.5 : i / (data.length - 1));
  const y = (v: number) => T + (H - T - B) * (1 - v / topo);
  const pts = data.map((d, i) => `${x(i)},${y(d.sent)}`).join(' ');
  const ticks: number[] = [];
  for (let v = 0; v <= topo + passo / 2; v += passo) ticks.push(v);
  const col = (W - L - R) / Math.max(data.length - 1, 1);
  const h = hover === null ? null : data[hover];
  return <div className="week-chart">
    <svg viewBox={`0 0 ${W} ${H}`} role="img" aria-label="Envios por dia nos últimos 7 dias" onMouseLeave={() => setHover(null)}>
      <defs><linearGradient id="week-fill" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stopColor="#1f6bff" stopOpacity=".26" /><stop offset="1" stopColor="#1f6bff" stopOpacity=".02" /></linearGradient></defs>
      {ticks.map(v => <g key={v}><line x1={L} x2={W - R} y1={y(v)} y2={y(v)} className="week-grid" /><text x={L - 10} y={y(v) + 4} textAnchor="end" className="week-axis">{curto(v)}</text></g>)}
      {data.map((d, i) => <text key={d.day} x={x(i)} y={H - 8} textAnchor="middle" className="week-axis">{DIAS[diaDe(d.day).getDay()]}</text>)}
      <polygon points={`${x(0)},${y(0)} ${pts} ${x(data.length - 1)},${y(0)}`} fill="url(#week-fill)" />
      <polyline points={pts} className="week-line" />
      {hover !== null && <line x1={x(hover)} x2={x(hover)} y1={T} y2={y(0)} className="week-cross" />}
      {data.map((d, i) => <circle key={d.day} cx={x(i)} cy={y(d.sent)} r={hover === i ? 6 : 4.5} className="week-dot" />)}
      {data.map((d, i) => <rect key={d.day} x={x(i) - col / 2} y={0} width={col} height={H} fill="transparent" onMouseEnter={() => setHover(i)} onFocus={() => setHover(i)} tabIndex={0} aria-label={`${DIAS[diaDe(d.day).getDay()]}: ${num(d.sent)} envios`} />)}
    </svg>
    {h && <div className="week-tip" style={{ left: `${x(hover!) / W * 100}%`, top: `${y(h.sent) / H * 100}%` }}><b>{num(h.sent)} {h.sent === 1 ? 'envio' : 'envios'}</b><small>{DIAS[diaDe(h.day).getDay()]}, {diaDe(h.day).toLocaleDateString('pt-BR', { day: '2-digit', month: '2-digit' })}</small></div>}
    <table className="sr-only"><caption>Envios por dia nos últimos 7 dias</caption><tbody>{data.map(d => <tr key={d.day}><th>{diaDe(d.day).toLocaleDateString('pt-BR')}</th><td>{d.sent}</td></tr>)}</tbody></table>
  </div>;
}

export default function Home({ after }: { after?: React.ReactNode }) {
  const [d, setD] = useState<any>();
  const [off, setOff] = useState(false);
  const [joined, setJoined] = useState<number | null>(null);
  const [parados, setParados] = useState<Store[]>([]);
  const nav = useNavigate();
  useEffect(() => {
    api.get('/api/dashboard').then(r => { setD(r.data); setOff(false); }).catch(() => setOff(true));
    // Quem entrou nos grupos em 7 dias (pelo link ou adicionado). Sem WhatsApp ligado, o bloco mostra um traço.
    api.get('/api/whatsapp/groups/growth?period=7d').then(r => setJoined((r.data.days || []).reduce((s: number, x: any) => s + (x.link || 0) + (x.added || 0), 0))).catch(() => setJoined(null));
  }, []);
  const sent = d?.sent || 0, failed = d?.failed || 0;
  const success = sent + failed > 0 ? Math.round(sent / (sent + failed) * 100) + '%' : '—';
  const week: { day: string; sent: number }[] = d?.week || [];
  const weekTotal = week.reduce((s, x) => s + x.sent, 0);
  const steps = [{ label: 'Criar sua conta', done: true, to: null }, { label: 'Conectar Mercado Livre', done: (d?.accounts || 0) > 0, to: '/config' }, { label: 'Configurar Shopee Affiliate', done: (d?.accounts || 0) > 0, to: '/config' }, { label: 'Adicionar canal de envio', done: (d?.channels || 0) > 0, to: '/channels' }, { label: 'Criar primeira automação', done: (d?.automations || 0) > 0, to: '/automations/new' }, { label: 'Adicionar produtos', done: (d?.products || 0) > 0, to: '/products' }];
  const doneCount = steps.filter(s => s.done).length;
  const nextIdx = steps.findIndex(s => !s.done);
  return <section className="page home">
    <div className="hero">
      <div><h1>Bem-vindo ao<br />Robô de Ofertas 2.0!</h1><p>Seu painel completo para gerenciar ofertas, grupos e automações.</p></div>
      <div className="hero-art" aria-hidden="true"><ShoppingCart size={120} strokeWidth={1.8} /><span><Percent size={30} strokeWidth={3} /></span></div>
    </div>

    <div className="tiles">
      <button className="tile tile-blue" onClick={() => nav('/channels')} title="Pessoas que entraram nos seus grupos nos últimos 7 dias"><UsersRound size={40} /><strong>{joined === null ? '—' : num(joined)}</strong><small>Membros novos · 7 dias</small></button>
      <button className="tile tile-green" onClick={() => nav('/logs')} title="Eventos das automações nos últimos 7 dias"><TrendingUp size={40} /><strong>{d ? num(d.activity7d ?? 0) : '—'}</strong><small>Atividades · 7 dias</small></button>
      <button className="tile tile-orange" onClick={() => nav('/sends')} title="Ofertas enviadas desde o início"><Send size={40} /><strong>{d ? num(sent) : '—'}</strong><small>Envios</small></button>
      <button className="tile tile-purple" onClick={() => nav('/sends')} title="Envios que deram certo, do total de enviados e com falha"><CheckCircle2 size={40} /><strong>{d ? success : '—'}</strong><small>Sucesso</small></button>
    </div>

    <StoreMonitor onChange={l => setParados(l.filter(s => s.status === 'error'))} />

    <div className="home-grid">
      <div className="dash-card">
        <button className="dash-head" onClick={() => nav('/sends')}><BarChart3 size={22} /><b>Envios dos Últimos 7 Dias</b><ChevronRight size={20} /></button>
        <div className="dash-body">{week.length ? <><WeekChart data={week} />{weekTotal === 0 && <p className="hint" style={{ margin: '4px 0 0' }}>Nenhum envio nos últimos 7 dias.</p>}</> : <p className="hint" style={{ margin: 0 }}>{off ? 'Não consegui carregar os envios agora.' : 'Carregando...'}</p>}</div>
      </div>
      <div className="dash-card">
        <div className="dash-head"><Zap size={22} className="bolt" /><b>Ações Rápidas</b></div>
        <div className="dash-body quick">
          <button className="quick-btn q-green" onClick={() => nav('/automations')}><Play size={22} /> Iniciar Envio</button>
          <button className="quick-btn q-blue" onClick={() => nav('/products')}><Plus size={22} /> Cadastrar Produto</button>
          <button className="quick-btn q-orange" onClick={() => nav('/channels')}><UserPlus size={22} /> Adicionar ao Grupo</button>
          <button className="quick-btn q-purple" onClick={() => nav('/config')}><Settings size={22} /> Configurações</button>
        </div>
      </div>
    </div>

    {off
      ? <div className="health health-off"><span className="health-icon"><WifiOff size={30} /></span><div><b>Sem resposta do sistema</b><small>Não consegui falar com o Robô de Ofertas 2.0. Confira se ele está ligado (ícone perto do relógio).</small></div><span className="health-pill"><WifiOff size={18} /> Offline</span></div>
      : parados.length > 0
      ? <div className="health health-warn"><span className="health-icon"><AlertTriangle size={30} /></span><div><b>Sistema no ar, mas com loja parada</b><small>{parados.map(s => s.name).join(' e ')} sem enviar ofertas. Veja o motivo no Monitor de Envios, lá em cima.</small></div><span className="health-pill"><Wifi size={18} /> Online</span></div>
      : <div className="health"><span className="health-icon"><CheckCircle2 size={34} /></span><div><b>Sistema funcionando!</b><small>Online e pronto para usar.{d?.pending > 0 ? ` ${num(d.pending)} ${d.pending === 1 ? 'envio' : 'envios'} na fila.` : ''}</small></div><span className="health-pill"><Wifi size={18} /> Online</span></div>}

    {d && doneCount < steps.length && <div className="setup"><div className="setup-head"><div><h2>Comece por aqui</h2><p>Complete a configuração para ativar o fluxo automático.</p></div><span>{doneCount} de {steps.length}</span></div><div className="progress"><div style={{ width: `${Math.round(doneCount / steps.length * 100)}%` }} /></div>{steps.map((s, i) => <div className="setup-item" key={s.label}><div className={`step ${s.done ? 'done' : i === nextIdx ? 'current' : ''}`}>{s.done ? <CheckCircle2 size={18} /> : i + 1}</div><span>{s.label}</span>{i === nextIdx && s.to && <button className="outline" onClick={() => nav(s.to!)}>Configurar <ChevronRight size={17} /></button>}</div>)}</div>}

    <div className="card"><GroupGrowth inCard /></div>
    {after}
  </section>;
}
