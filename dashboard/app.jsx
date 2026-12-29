import {useState,useEffect,useRef,useId,useLayoutEffect} from 'react'
import {createRoot} from 'react-dom/client'
import {ChevronRight,Shield,Bot,Ban,Info,KeyRound,ShieldAlert,Activity,LayoutGrid,Send,Users,Server,RefreshCw,CalendarDays,Bell,TriangleAlert,Inbox,UserPlus,MessageSquare,ArrowUpRight,ChartNoAxesCombined,CheckCircle2,Database,Cpu,MemoryStick,Clock3} from 'lucide-react'
import History,{Trend} from './History'
import './app.css'

const tabs = [['Обзор',LayoutGrid],['Сообщения',Send],['Аудитория',Users],['Система',Server],['Gateway',Activity],['Безопасность',ShieldAlert]]
const metrics = {sent:'Отправлено', users:'Новые пользователи', errors:'Ошибки отправки'}
const fmt = n => n == null ? '—' : n.toLocaleString('ru-RU')
const date = d => d.slice(5).split('-').reverse().join('.')
const time = d => d ? new Date(d).toLocaleTimeString('ru-RU',{timeZone:'Europe/Moscow'}) : '—'
const mb = n => n == null ? '—' : fmt(Math.round(n/1e6))+' МБ'
function Card({icon:Icon,label,value,note,color='blue'}){
    return <article className={'card '+color}><div className="label"><span><Icon size={18}/></span>{label}</div>
        <strong>{fmt(value)}</strong><small>{note}</small></article>
}
function Chart({rows,metric,setMetric}){
    const [focus,setFocus]=useState(null)
    const max=Math.max(1,...rows.map(r=>r[metric]||0))
    const step=Math.ceil(max/4)
    const x=i=>i*100/(rows.length-1)
    const y=n=>100-100*n/(4*step)
    const points=rows.flatMap((r,i)=>r[metric]==null?[]:[[x(i),y(r[metric])]])
    const color=metric==='users'?'#7654dc':metric==='errors'?'#e46846':'#2067eb'
    const active=rows[focus]
    return <article className="chart">
        <div className="split"><h2>Динамика по дням</h2>{setMetric?<select aria-label="Показатель графика" value={metric} onChange={e=>setMetric(e.target.value)}>
            {Object.entries(metrics).map(([k,t])=><option key={k} value={k}>{t}</option>)}</select>:<small>{metrics[metric]}</small>}</div>
        <div className="plot" onPointerLeave={()=>setFocus(null)}>
            {[0,1,2,3,4].map(i=><div key={i} className="gridline" style={{bottom:i*25+'%'}}><span>{fmt(i*step)}</span></div>)}
            {points.length?<svg width="100%" height="100%" viewBox="0 0 100 100" preserveAspectRatio="none">
                <defs><linearGradient id="wash" x1="0" x2="0" y1="0" y2="1"><stop stopColor={color} stopOpacity=".23"/><stop offset="100%" stopColor={color} stopOpacity=".01"/></linearGradient></defs>
                <polygon points={points[0][0]+',100 '+points.join(' ')+' 100,100'} fill="url(#wash)"/>
                <polyline points={points.join(' ')} stroke={color} fill="none" strokeWidth="2.6" vectorEffect="non-scaling-stroke" strokeLinejoin="round"/>
            </svg>:<div className="empty">Пока нет данных об отправках</div>}
            {rows.map((r,i)=><button key={r.date} aria-label={date(r.date)+' '+fmt(r[metric])} className="hit"
                onFocus={()=>setFocus(i)} onBlur={()=>setFocus(null)} onPointerEnter={()=>setFocus(i)} onClick={()=>setFocus(i)}
                style={{left:x(i)+'%',width:100/(rows.length-1)+'%'}}>
                {r[metric]!=null&&(rows.length<=7||i===rows.length-1||focus===i)&&<i style={{top:y(r[metric])+'%',borderColor:color}}/>}
                {(i%Math.ceil(rows.length/6)===0&&i<rows.length-2||i===rows.length-1)&&<span>{date(r.date)}</span>}
            </button>)}
            {active&&<div className="tip" style={{left:Math.min(83,Math.max(17,x(focus)))+'%'}}>{date(active.date)} · {fmt(active[metric])}</div>}
        </div>
    </article>
}
function Table({title,cols,rows,empty='Нет данных'}){
    return <article><h2>{title}</h2><div className="scroll"><table><thead><tr>{cols.map(c=><th key={c}>{c}</th>)}</tr></thead>
        <tbody>{rows.map((row,i)=><tr key={i}>{row.map((v,j)=><td key={j} data-label={cols[j]}>{v}</td>)}</tr>)}</tbody></table>
        {!rows.length&&<p className="quiet">{empty}</p>}</div></article>
}
function Status({state}){
    return <span className={'status '+state}><i/>{({UP:'В норме',STARTING:'Запуск',DOWN:'Недоступен',DEGRADED:'Есть сбои'})[state]||'Нет данных'}</span>
}
const incidentTime = seconds => new Date(seconds*1000).toLocaleString('ru-RU',{
    timeZone:'Europe/Moscow',day:'2-digit',month:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit'
})
function Incidents({summary,now}){
    const stale = summary && now-summary.asOf>90
    const rows = (summary?.items||[]).map(i=>{
        const duration=Math.max(0,(i.recovered??(stale?summary.asOf:now))-i.started)
        const elapsed=[Math.floor(duration/3600), Math.floor(duration/60)%60,duration%60]
            .map(n=>String(n).padStart(2,'0')).join(':')
        return ['#'+i.id,incidentTime(i.started),i.planned?'Обслуживание · '+i.reason:i.reason,
            elapsed,fmt(i.sent),i.recovered?incidentTime(i.recovered):<b className="ongoing">Не завершён</b>]
    })
    return <section className="incidents">
        {stale&&<small>Сводка устарела. Данные на {incidentTime(summary.asOf)} МСК.</small>}
        <Table title="Последние 10 инцидентов · МСК"
            cols={['№','Начало','Причина','Длительность','Заглушки','Восстановление']}
            rows={rows} empty={summary?'Инцидентов пока нет':'Сводка шлюза недоступна'}/>
    </section>
}
function formatDowntime(seconds){
    const parts = [
        [Math.floor(seconds/86400), 'д'],
        [Math.floor(seconds/3600)%24, 'ч'],
        [Math.floor(seconds/60)%60, 'мин'],
        [seconds%60, 'с']
    ]
    return parts.filter(([n])=>n>0).map(([n,unit])=>n+' '+unit).join(' ') || '0 с'
}

function Gateway({summary,now}){
    const g=summary?.gateway
    if(!g)return <article>Статистика шлюза пока недоступна</article>
    const duration=summary.asOf-g.since
    const percent=(n,total)=>total>0?fmt(Number((100*n/total).toFixed(3)))+'%':'—'
    const stale=now-summary.asOf>90
    return <section className="gateway">
        <small>{stale?'Сводка устарела. ':''}Замер в {time(summary.asOf*1000)} МСК · Счётчики с запуска шлюза {incidentTime(g.started)} МСК</small>
        <div className="cards">
            <Card icon={Activity} label="Circuit Breaker" color={g.open?'amber':'green'} value={g.open?'OPEN':'CLOSED'} note={g.open?'Запросы на паузе':'Пропускает запросы'}/>
            <Card icon={Cpu} label="ThreadPool" value={g.busy+' из '+g.workers} note="Потоков занято"/>
            <Card icon={Inbox} label="Очередь" value={g.waiting+' из '+g.capacity} note={'Отдельно ждут порядка команд · '+g.ordered}/>
            <Card icon={TriangleAlert} label="Rate Limiter" color="amber" value={g.rejected} note="Отклонено запросов"/>
            <Card icon={Send} label="Запросы пользователей" value={g.calls} note="Передано в JVM"/>
            <Card icon={CheckCircle2} label="Успешные запросы" color="green" value={percent(g.accepted,g.calls)} note={fmt(g.accepted)+' из '+fmt(g.calls)+' к JVM'}/>
            <Card icon={Clock3} label="Ответ JVM" color="violet" value={g.calls?fmt(Number((g.elapsedMs/g.calls).toFixed(1)))+' мс':'—'} note="В среднем с учётом ошибок"/>
            <Card icon={Server} label="Uptime · 30 дней" color="green" value={percent(duration-g.downtime,duration)} note={'По инцидентам с '+incidentTime(g.since)+' МСК · простой '+formatDowntime(g.downtime)}/>
        </div>
        <Incidents summary={summary} now={Math.floor(now)}/>
    </section>
}

function Page({data,tab,days,go}){
    const [metric,setMetric]=useState(data.since?'sent':'users')
    const {health:h,users:u}=data
    const rows=Object.entries(data.days).sort(([a],[b])=>a.localeCompare(b)).slice(-days).map(([date,d])=>{
        const known=data.since&&date>=data.since
        return {date,users:d.users||0,failed:d.failed||0,alert:known?d.alert||0:null,
            top:known?d.top||0:null, sent:known?(d.alert||0)+(d.top||0)+(d.other||0):null,errors:known?d.errors||0:null}
    })
    const sum=k=>rows.reduce((s,r)=>s+(r[k]||0),0)
    const sent=sum('sent'),alerts=sum('alert'),top=sum('top'),q=h.queue||{},res=h.resources
    const label='За '+days+' дн.'
    const latest=rows.slice().reverse()
    const system=[['PostgreSQL',h.database.status],...Object.entries(h.workers).map(([k,v])=>[({'metric-history':'История метрик','delivery':'Dispatcher','database-metrics':'Статистика БД','price-cleanup':'Очистка котировок','telegram':'Telegram','rankings':'Rankings','rsi':'Rsi'})[k]||k.replace('prices-','Котировки '),v.status])]
    const status=<article><div className="split"><h2>Состояние сервисов</h2>{tab===0&&<button className="link" onClick={()=>go(3)}>Подробнее <ArrowUpRight size={16}/></button>}</div>
        {system.map(([k,v])=><div className="row" key={k}>{k}<Status state={v}/></div>)}</article>
    const daily=<Table title="Статистика по дням" cols={['Дата','Отправлено','Сигналы','Топ-5','Ошибки','Новые']} rows={latest.map(r=>[date(r.date),fmt(r.sent),fmt(r.alert),fmt(r.top),fmt(r.errors),fmt(r.users)])}/>
    const types=[
        ['Ценовые сигналы',alerts,'#286bf0'],
        ['Ответы на /top',top,'#8554da'],
        ['Другие сообщения',sent-alerts-top,'#20b59b']
    ]
    let offset=0
    const segments=sent?types.map(([,count,color])=>{
        const start=offset
        offset+=count
        return color+' '+start/sent*100+'% '+offset/sent*100+'%'
    }).join(', '):null
    const ring=<article><h2>Типы сообщений</h2>
        <div className="ring" style={{background:segments?'conic-gradient('+segments+')':'#edf1f7'}}>
            <div><strong>{fmt(sent)}</strong><small>отправлено</small></div></div>
        {types.map(([title,count,color])=><div className="legend" key={title}>
            <i style={{background:color}}/>{title}<b>{fmt(count)}</b>
        </div>)}
        <small className="notice">Включены /top, /top_session, /top_week и /top_month</small>
    </article>
    const errors=data.errors.filter(e=>e.date>=rows[0].date).sort((a,b)=>b.date.localeCompare(a.date))
    if(tab===4)return <Gateway summary={data.incidents} now={Date.parse(h.time)/1000}/>
    if(tab===3)return <>
        <div className="cards">
            <Card icon={Cpu} label="CPU сервера" value={res.environmentCpuPercent==null?'—':res.environmentCpuPercent+'%'} note="Текущая нагрузка"/>
            <Card icon={MemoryStick} color="violet" label="Память JVM" value={mb(res.processResidentBytes)} note="Оперативная память"/>
            <Card icon={Database} color="green" label="PostgreSQL" value={mb(h.database.storage?.sizeBytes)} note={h.database.storage?.quoteCount == null ? 'Котировок · нет данных' : 'Котировок · ≈ '+fmt(h.database.storage.quoteCount)}/>
            <Card icon={Clock3} color="amber" label="Время работы" value={Math.floor(h.uptimeSeconds/3600)+' ч '+Math.floor(h.uptimeSeconds/60)%60+' мин'} note="С запуска JVM"/>
        </div>
        <History updated={h.time}/>
        <Incidents summary={data.incidents} now={Math.floor(Date.parse(h.time)/1000)}/>
        <div className="pair">{status}<Table title="Последний опрос бирж" cols={['Рынок','Опрос, МСК','Тикеры','Обновлено','Ошибки']} rows={Object.entries(h.markets||{}).map(([k,m])=>[k,time(m.lastPollAt),m.tracked,m.updated,m.failed])}/></div></>
    if(tab===2)return <>
        <div className="cards">
            <Card icon={Users} label="Пользователи" value={u.total} note="Всего без администратора"/>
            <Card icon={UserPlus} color="violet" label="Новые" value={sum('users')} note={label}/>
            <Card icon={Activity} color="green" label="Активные" value={u.active} note="За последние 24 часа"/>
            <Card icon={Inbox} color="amber" label="Заблокировали" value={u.blocked} note="Сейчас"/>
        </div><Chart rows={rows} metric="users"/>
        <UserActivity key={days} days={days} updated={h.time}/></>
    return <>
        <div className="cards">
            <Card icon={Send} label="Отправлено" value={sent} note={label+' · Telegram'}/>
            {tab===0?<Card icon={UserPlus} color="violet" label="Новые пользователи" value={sum('users')} note={fmt(u.total)+' всего'}/>:<Card icon={Bell} label="Ценовые сигналы" color="violet" value={alerts} note={label}/>}
            <Card icon={TriangleAlert} color="amber" label="Ошибки отправки" value={sum('errors')} note="Неудачные попытки"/>
            <Card icon={Inbox} color="green" label="В очереди" value={q.pending} note={fmt(q.retrying)+' повторных сейчас'}/>
        </div>
        {(!data.since||data.since>=rows[0].date)&&<small className="notice">{data.since?'Отправки и ошибки учитываются с '+date(data.since)+'.':'Счётчики отправок запущены. Первых данных пока нет.'} Учитываются сообщения основного сервиса.</small>}
        {tab===0?<><div className="wide"><Chart rows={rows} metric={metric} setMetric={setMetric}/>{ring}</div>
            <div className="pair">{status}<article><h2>Сейчас в боте</h2>
                {[[Users,'Активные за 24 часа',u.active],[ChartNoAxesCombined,'Тикеры под наблюдением',u.tracked],[MessageSquare,'Отзывы без ответа',u.feedback],[TriangleAlert,'Отклонено Telegram',q.rejected],[Activity,'Ошибки обработки за '+days+' дн.',sum('failed')]].map(([Icon,t,v])=><div key={t} className="row"><Icon size={17}/>{t}<b>{fmt(v)}</b></div>)}
            </article></div></>:<div className="wide">{daily}<section>{ring}<Table title="Ошибки отправки" cols={['Дата','Причина','Попытки']} rows={errors.map(e=>[date(e.date),e.reason,e.total])} empty="Ошибок за период нет"/></section></div>}
    </>
}
const countries=new Intl.DisplayNames(['ru'],{type:'region',fallback:'none'})
function Country({code}){
    if(!code||!/^[A-Z]{2}$/.test(code)||!countries.of(code))return 'Не определена'
    return <span className="country"><img alt="" width="24" height="18" src={'/admin/flags/'+code.toLowerCase()+'.svg'}
        onError={e=>e.currentTarget.hidden=true}/>{code==='US'?'США':countries.of(code)}</span>
}

const activityLabels={
    message:'Сообщение',unknown:'Неизвестная команда',
    blocked:'Блокировка бота',unblocked:'Разблокировка бота'
}
function UserActivity({days,updated}){
    const [pages,setPages]=useState([]),[result,setResult]=useState(null),[error,setError]=useState(false)
    const before=pages.at(-1)
    useEffect(()=>{
        const controller=new AbortController()
        setError(false)
        fetch('/admin/api/stats?activity='+days+(before?'&before='+before:''),{
            cache:'no-store',signal:AbortSignal.any([controller.signal,AbortSignal.timeout(12000)])
        }).then(r=>{if(!r.ok)throw Error();return r.json()})
            .then(data=>{if(!controller.signal.aborted)setResult(data)})
            .catch(()=>{if(!controller.signal.aborted)setError(true)})
        return ()=>controller.abort()
    },[days,before,updated])
    function move(next){setResult(null);setPages(next)}
    return <section className="logins user-activity">
        {error?<div role="alert">Не удалось загрузить историю. Нажмите «Обновить».</div>:!result?<p>Загрузка истории…</p>:
            <Table title="История активности пользователей" cols={['Событие, МСК','Telegram ID','Действие','Запись в БД, МСК','ID обновления']}
                rows={result.items.map(r=>[incidentTime(r.event/1000),r.user,activityLabels[r.action]??r.action,
                    incidentTime(r.recorded/1000)+'.'+String(r.recorded%1000).padStart(3,'0'),r.update??'—'])}
                empty="За выбранный период событий нет"/>}
        <div className="split">
            <small>Без администратора · Тексты и аргументы команд скрыты</small>
            {(pages.length>0||result?.more)&&<div className="range">
                <button disabled={!pages.length} onClick={()=>move(pages.slice(0,-1))}>Назад</button>
                <span>{pages.length+1}</span>
                <button disabled={error||!result?.more} onClick={()=>move([...pages,result.items.at(-1).id])}>Далее</button>
            </div>}
        </div>
    </section>
}

function LoginFailures({updated}){
    const [pages,setPages]=useState([]),[result,setResult]=useState(null),[error,setError]=useState(false)
    const before=pages.at(-1)
    useEffect(()=>{
        const controller=new AbortController()
        setError(false)
        fetch('/admin/api/login-failures'+(before?'?before='+before:''),{
            cache:'no-store',signal:AbortSignal.any([controller.signal,AbortSignal.timeout(12000)])
        }).then(r=>{if(!r.ok)throw Error();return r.json()})
            .then(data=>{if(!controller.signal.aborted)setResult(data)})
            .catch(()=>{if(!controller.signal.aborted)setError(true)})
        return ()=>controller.abort()
    },[before,updated])
    function move(next){setResult(null);setPages(next);window.scrollTo(0,0)}
    return <section className="logins">
        <small>Последние 30 дней · Время московское · Страна определена по IP</small>
        {error?<div role="alert">Не удалось загрузить журнал. Нажмите «Обновить».</div>:!result?<p>Загрузка журнала…</p>:
            <Table title="Неудачные входы" cols={['Дата и время','Логин','IP-адрес','Страна','Длина пароля','Всего попыток с IP','Попыток с этим логином и IP']}
                rows={result.items.map(item=>[incidentTime(Date.parse(item.time)/1000),
                    <bdi>{item.login??'Не указан'}</bdi>,item.ip,<Country code={item.country}/>,item.length??"—",item.ipTotal??"—",item.login?item.loginTotal??"—":"—"])}
                empty="За этот период неудачных входов нет"/>}
        <div className="split">
            <a href="https://db-ip.com/" target="_blank" rel="noreferrer">IP Geolocation by DB-IP</a>
            <div className="range">
                <button disabled={!pages.length} onClick={()=>move(pages.slice(0,-1))}>Назад</button>
                <span>{pages.length+1}</span>
                <button disabled={error||!result?.more} onClick={()=>move([...pages,result.items.at(-1).id])}>Далее</button>
            </div>
        </div>
    </section>
}

const sections=['','messages','users','system','gateway','security']
const reportTabs=['#ssh','#firewall','#blocks']
const currentTab=()=>['#logins','#traffic'].includes(location.hash)||reportTabs.includes(location.hash)?5:Math.max(0,sections.indexOf(location.hash.slice(1)))
const reasons={config:'Конфигурационные файлы',vulnerability:'Уязвимость',adminScan:'Сканирование админок',cgi:'Сканирование CGI',cctv:'Сканирование CCTV',vpn:'Сканирование VPN',http:'Запрос по HTTP',router:'Панели роутеров',auth:'Неудачная авторизация',forbidden:'Доступ запрещён',server:'Ошибка сервера',badRequest:'Некорректный запрос',env:'Файлы .env',vcs:'Поиск файлов VCS (Git, SVN, etc.)',wordpress:'WordPress',tools:'Служебные панели',system:'Системные файлы',rate:'Превышение лимита'}
const hourLabel=t=>time(t*1000).slice(0,5)

function Traffic({data}){
    const [selected,focus]=useState(23)
    const active=data.hours[selected].ts+3600<=data.since?23:selected
    const peak=Math.max(1,...data.hours.map(h=>h.total))
    const row=data.hours[active]
    return <article>
        <div className="split"><h2>Запросы по часам</h2><small>МСК</small></div>
        <div className="traffic-key">
            <b>{hourLabel(Math.max(row.ts,data.since))}–{hourLabel(row.ts+3600)}</b>
            <span>Всего {fmt(row.total)}</span><span>Подозрительные {fmt(row.flagged)}</span>
        </div>
        <div className="traffic">{data.hours.map((h,i)=>{
            const missing=h.ts+3600<=data.since
            return <button key={i} disabled={missing} aria-pressed={i===active}
                aria-label={hourLabel(h.ts)+' · '+h.total+' запросов, подозрительных '+h.flagged}
                onFocus={()=>focus(i)} onClick={()=>focus(i)} onPointerEnter={()=>{if(!missing)focus(i)}}>
                <i style={{height:100*h.total/peak+'%'}}/><i style={{height:100*h.flagged/peak+'%'}}/>
            </button>
        })}</div>
        <div className="traffic-axis">{[0,6,12,18,24].map(i=><small key={i}>{hourLabel(data.asOf-(24-i)*3600)}</small>)}</div>
    </article>
}

// Match reviewed request signatures. Links come from reviewed rules, never from request data.
const nemesIis={id:'CVE-2026-142748',device:'NemesIIS · Microsoft IIS / ASP.NET',
    url:'https://www.microsoft.com/en-us/security/blog/2026/12/11/critical-asp-net-iis-vulnerabilities-exploitation-mitigation-Microsoft-defender-guidance/'}
const shellRule={id:'CVE-2016-20016',device:'MVPower DVR · JAWS',
    url:'https://www.cve.org/CVERecord?id=CVE-2016-20016'}
const tbkDvr={id:'CVE-2024-3721',device:'Видеорегистратор (DVR)',
    url:'https://www.cve.org/CVERecord?id=CVE-2024-3721'}
const sapUploader={id:'CVE-2025-31324',device:'SAP NetWeaver Visual Composer',
    url:'https://nvd.nist.gov/vuln/detail/CVE-2025-31324'}
const vulnerabilityRules=[
    {method:'POST',path:'/GponForm/diag_Form',id:'CVE-2018-10562',device:'DASAN GPON',
        url:'https://github.com/advisories/GHSA-6x97-cqx6-mvmq'},
    {method:'POST',path:'/goform/set_prohibiting',id:'CVE-2025-29635',device:'D-Link DIR-823X',
        url:'https://www.akamai.com/blog/security-research/cve-2025-29635-mirai-campaign-targets-d-link-devices'}
]

const banReasons={
    distributed:'Распределённое сканирование — 4 разных IP из одной /24 за 24 часа',
    ports:'Сканирование портов — 5 портов за сутки',
    lapi:'Сканирование CCTV · /LAPI/',
    ptzConfig:'Сканирование CCTV · настройки PTZ',
    apiConfig:'Поиск конфигурационных файлов · /api/config',
    restSettings:'Поиск конфигурационных файлов · /rest/settings',
    env:'Поиск конфигурационных файлов',
    wordpress:'Поиск конфигурационных файлов',
    router:'Сканирование панелей роутеров',
    adminScan:'Сканирование админок',cgi:'Сканирование CGI',cctv:'Сканирование CCTV',vpn:'Сканирование VPN',
    vulnerability:'Попытка эксплуатации уязвимости',
    vcs:reasons.vcs
}

function topIpRow(row,block){
    const address=<span className="request-ip" key={row.ip}>
        {row.lastRequest?<span className="ip-last"><DetailTip clickOnly
            label={row.ip+' · Последнее обращение'}
            text={'Последнее обращение · '+moscowDateTime.format(row.lastRequest*1000)+' МСК'}>
            <bdi>{row.ip}</bdi>
        </DetailTip></span>:<bdi>{row.ip}</bdi>}
        {block?.blocked&&<BlockedIcon automatic={block.automatic} reason={block.banReason}/>}
    </span>
    let status='Нет данных'
    if(block?.blocked===false)status='Нет'
    if(block?.blocked){
        const date=block.bannedAt&&new Date(block.bannedAt*1000)
        status=<span className="top-block">
            {date?<time dateTime={date.toISOString()}>{moscowDateTime.format(date)}</time>:'Дата неизвестна'}
            {block.subnet&&<small>Подсеть {block.subnet}</small>}
        </span>
    }
    return [address,<Country code={row.country}/>,fmt(row.count),status]
}

function BlockedIcon({automatic,reason}){
    const cause=banReasons[reason]
    if(automatic)return <span className="auto-ban"><DetailTip label={'Заблокирован автоматически на всех портах'+(cause?' · '+cause:'')}>
        <Bot size={17} aria-hidden="true"/><Ban size={15} aria-hidden="true"/>
    </DetailTip></span>
    return <span title="Заблокирован на всех портах" role="img" aria-label="Заблокирован на всех портах"><Ban size={15} aria-hidden="true"/></span>
}

const bodyNotes={
    legacy:'Причина скрытия не записана в старом журнале.',
    invalid:'Не удалось прочитать запись журнала.',
    large:'Тело превышает лимит 8 КБ.',
    json:'Не удалось разобрать JSON.',
    form:'Не удалось разобрать поля формы.',
    sensitive:'Строка похожа на секрет.',
    format:'Формат тела не поддерживается.',
    depth:'Слишком много уровней вложенности.',
    error:'Ошибка обработки тела в nginx.',
    blank:'Тело содержит только пробельные символы.',
    masked:'Возможные секреты заменены на ***.',
    tags:'Сохранены только теги без атрибутов и текста.',
    short:'Показано начало тела в пределах 2 КБ.'
}
function bodyDetails(r){
    const reason=r.bodyReason
    if(!reason&&r.body==='binary') return 'Двоичные данные пропущены'
    if(!reason&&r.body==='hidden') return <>Содержимое скрыто. {bodyNotes.legacy}</>
    const [kind,short]=reason?.split('_')||[]
    const note=bodyNotes[kind]
    if(kind==='shape'&&r.body) return <>{r.body}<br/><small>
        Показана структура запроса.{r.body.includes('***')&&' Скрытые значения заменены на ***.'}
        {r.body.endsWith('...')&&' Запись сокращена.'}
    </small></>
    if(!note) return r.body||(r.bodyBytes===0?'Пустое':'Недоступно')
    const visible=['masked','tags','short'].includes(kind)
    return <>{visible?r.body:'Содержимое скрыто.'}<br/><small>{note}{short&&' '+bodyNotes.short}</small></>
}
function RequestLog({rows,server,bans,onBan,busy,message,blockedOnly,onFilter,loading,filterError}){
    const causes={
        plain_http:'На HTTPS-порт пришёл обычный HTTP-запрос',
        missing_host:'Отсутствует заголовок Host',
        invalid_host:'Недопустимый заголовок Host',
        duplicate_host:'Дублируется заголовок Host',
        invalid_header:'Некорректный заголовок запроса',
        long_header:'Слишком большой заголовок запроса',
        invalid_method:'Некорректный HTTP-метод',
        invalid_request:'Некорректная строка запроса',
        invalid_version:'Некорректная версия протокола',
        invalid_length:'Некорректный размер тела',
        invalid_chunks:'Повреждён фрагмент тела запроса',
        access_denied:'Запрос запрещён правилом Nginx',
        rate_limit:'Сработало ограничение частоты запросов',
        connect_failed:'Nginx не смог подключиться к сервису',
        upstream_timeout:'Истекло время ожидания ответа сервиса',
        upstream_closed:'Сервис закрыл соединение до завершения ответа',
        upstream_header:'Сервис вернул некорректный заголовок',
        invalid_query:'Недопустимые параметры запроса',dashboard_failed:'Не удалось загрузить данные админки'}
    const statuses={401:'Учётные данные отклонены',403:'Доступ запрещён',429:'Превышен лимит запросов',
        502:'Некорректный ответ от сервиса',504:'Сервис не ответил вовремя'}
    const [opened,open]=useState(null)
    const cols=['Время, МСК','IP-адрес','Страна','Протокол','Категория','Запрос','Код']
    return <article>
        <div className="ban-heading">
            <h2>{server?'Ошибки сервера · 5xx':'Последние подозрительные запросы'}</h2>
            {!server&&<div className="ban-actions">
                <label className="ban-filter" title="Только IP, заблокированные за HTTP(S)-запросы">
                    <input type="checkbox" checked={blockedOnly} disabled={busy} onChange={e=>onFilter(e.target.checked)}/>
                    Только забаненные
                </label>
                {!blockedOnly&&!loading&&rows.length>0&&<button className="ban-page" disabled={busy||!bans?.eligible.length} onClick={onBan}>
                    {busy?'Блокировка…':'Забанить всех'}
                </button>}
            </div>}
        </div>
        {!server&&message&&<p role="status">{message}</p>}
        {!server&&!blockedOnly&&!loading&&rows.length>0&&<small>{!bans?'Не удалось проверить блокировки.':
            'Доступно для блокировки IP — '+bans.eligible.length}</small>}
        {filterError?<p role="alert">Не удалось проверить блокировки по HTTP(S). Обновите список или снимите фильтр.</p>:
        loading?<p role="status">Загрузка запросов…</p>:
        !rows.length?<p className="quiet">{server?'Ошибок сервера за период нет':blockedOnly?'Нет запросов от IP, заблокированных за HTTP(S).':'Подозрительных запросов за период нет'}</p>:
        <table className="requests">
            <thead><tr>{cols.map(c=><th key={c}>{c}</th>)}</tr></thead>
            {rows.map((r,i)=>{
                const key=JSON.stringify([i,r])
                const rule=r.vulnerability===tbkDvr.id?tbkDvr:r.vulnerability==='NemesIIS'?nemesIis:
                    /^\/developmentserver\/metadatauploader\/?$/i.test(r.path)?sapUploader:
                    /^\/shell\/?$/i.test(r.path)?shellRule:vulnerabilityRules.find(v=>v.method===r.method && v.path===r.path)
                const expanded=key===opened
                const params=r.parameterPreview || (r.parametersKnown?r.parameters.join(', ')||'Нет':'Нет данных')
                const details=[['Метод',r.method],['Путь',r.path],['Параметры',params],['User-Agent',r.userAgent],
                    ['Обработка',r.durationMs==null?null:fmt(r.durationMs)+' мс'],
                    ['Размер по заголовку',r.bodyBytes==null?null:fmt(r.bodyBytes)+' Б'],
                    ['Тело запроса',bodyDetails(r)],['Причина',causes[r.reason]||statuses[r.status]||
                        (r.kind==='cctv' && /^\/lapi\/v1\.0\/ptz\/customprotocal\/configuration\/?$/i.test(r.path) ? 'Запрошена настройка управления поворотной камерой (PTZ).' :
                        r.kind==='cctv' && /^\/lapi(?:\/|$)/i.test(r.path) ? 'Обращение к API системы видеонаблюдения (LAPI).' :
                        r.kind==='cctv' ? 'Запрошен ресурс веб-интерфейса камеры или видеорегистратора.' :
                        r.kind==='cgi' ? 'Обращение к каталогу CGI-скриптов.' :
                        r.kind==='vpn' ? 'Запрос на установку VPN-туннеля SSTP.' :
                        r.kind==='config' && r.status===404 ? 'Запрошены настройки сервера. Доступ не предоставлен.' :
                        r.kind==='env' && r.status===404 ? 'Попытка получить конфиг окружения. Доступ не предоставлен.' :
                            r.protocol==='HTTP' && r.status===404 ? 'На порту 80 доступна только проверка сертификата.' : 'Причина не зафиксирована')]]
                if(rule) details.push(['Уязвимость',<a href={rule.url} target="_blank" rel="noopener noreferrer">{rule.id}</a>])
                if(rule===tbkDvr) details.push(
                    ['Оборудование',rule.device],['Производитель','TBK'],['Модели','DVR-4104, DVR-4216'],
                    ['Тип','Инъекция команд ОС'],
                    ['Совпадение','Совпали путь и имена параметров. Эксплуатация не подтверждена.'],
                    ['Реакция','Бессрочный автобан на всех портах, кроме защищённых IP.']
                )
                else if(rule) details.push(
                    [(rule===nemesIis||rule===sapUploader)?'ПО':'Устройство',rule.device],
                    ['Совпадение',rule===nemesIis?'В пути запроса обнаружены признаки NemesIIS. Эксплуатация не подтверждена.':(rule===shellRule||rule===sapUploader)?'Совпал путь запроса. Эксплуатация не подтверждена.':'Совпали метод и путь запроса. Эксплуатация не подтверждена.']
                )
                return <tbody key={key} onKeyDown={e=>{if(e.key==='Escape')open(null)}}>
                    <tr className="request-row" onClick={()=>open(expanded?null:key)}>
                        {[incidentTime(r.ts),<span className="request-ip">{r.ip}
                            {!server&&(bans?.blocked.includes(r.ip)?<BlockedIcon automatic={bans.automatic?.includes(r.ip)} reason={bans.automaticReasons?.[bans.automatic?.indexOf(r.ip)]}/>:
                                bans?.protected?.includes(r.ip)&&<DetailTip label="Защищён от блокировки">
                                    <Shield size={16} aria-hidden="true"/>
                                </DetailTip>)}
                        </span>,<Country code={r.country}/>,r.protocol||'HTTPS',rule?'Уязвимость':reasons[r.kind],
                            <button className="request-path" title={r.request} aria-expanded={expanded}
                                aria-label={'Подробности запроса '+r.ip+' '+incidentTime(r.ts)}>
                                <bdi>{r.request||'Подробнее'}</bdi>
                            </button>,r.status].map((v,j)=><td key={j} data-label={cols[j]}>{v}</td>)}
                    </tr>
                    {expanded&&<tr className="request-info"><td colSpan={cols.length}>
                        <dl>{details.map(([title,value])=><div key={title}>
                            <dt>{title}</dt><dd><bdi>{value||'Нет данных'}</bdi></dd>
                        </div>)}</dl>
                        {r.parameters?.length>0&&!r.parameterPreview&&<small>В этой записи сохранились только имена параметров.</small>}
                        {r.parameterPreview?.includes('=***')&&<small>Значения с *** скрыты при записи в журнал.</small>}
                        {r.parametersTruncated&&<small>Показана часть параметров URL.</small>}
                    </td></tr>}
                </tbody>
            })}
        </table>}
    </article>
}

function CountryShares({countries,total}){
    return <article>
        <h2>Топ-10 стран · доля запросов</h2>
        {!total ? <p>За этот период запросов нет</p> : countries.map(({country,count})=>{
            const percent=100*count/total
            const label=percent>0 && percent<0.01?'<0,01':fmt(+percent.toFixed(2))
            return <div className="country-share" key={country}>
                <span><Country code={country}/></span>
                <b>{fmt(count)} ({label}%)</b>
                <div aria-hidden="true"><i style={{width:percent+'%'}}/></div>
            </div>
        })}
    </article>
}

const netTime=(ts,hourly=true)=>new Date(ts*1000).toLocaleString('ru-RU',{
    timeZone:'Europe/Moscow',day:'2-digit',month:'2-digit',
    ...(hourly?{hour:'2-digit',minute:'2-digit'}:{})
})
const netSize=n=>n==null?'—':n>=1e9?fmt(+(n/1e9).toFixed(2))+' ГБ':fmt(+(n/1e6).toFixed(1))+' МБ'
const fwSize=n=>n==null?'—':n>0&&n<10000?'<0,01 МБ':fmt(+(n/1e6).toFixed(2))+' МБ'
const dropShare=(passed,dropped)=>Number.isFinite(passed)&&Number.isFinite(dropped)&&passed>=0&&dropped>=0&&passed+dropped>0?
    100*dropped/(passed+dropped):null
const formatShare=value=>value==null?'—':(value>0&&value<0.1?'<0,1':fmt(+value.toFixed(1)))+'%'

function NetworkTraffic({updated}){
    const [range,pick]=useState('7d')
    const [data,setData]=useState(null)
    const [error,setError]=useState(false)
    const [page,setPage]=useState(0)
    useEffect(()=>{
        const controller=new AbortController()
        fetch('/admin/api/stats?traffic='+range,{cache:'no-store',signal:AbortSignal.any([controller.signal,AbortSignal.timeout(12000)])})
            .then(r=>{if(!r.ok)throw Error();return r.json()})
            .then(d=>{if(!controller.signal.aborted){setData(d);setError(false)}})
            .catch(()=>{if(!controller.signal.aborted)setError(true)})
        return ()=>controller.abort()
    },[range,updated])
    const hourly=range==='24h'
    const [showMeter,toggleMeter]=useState(true)
    const rows=(data?.points||[]).map(r=>({...r,
        droppedPercent:dropShare(r.fwPassed,r.fwDropped),
        allowedMB:r.fwPassed==null?null:r.fwPassed/1e6,blockedMB:r.fwDropped==null?null:r.fwDropped/1e6,
        incoming:r.rx==null?null:r.rx/1e6,outgoing:r.tx==null?null:r.tx/1e6,
        requests:r.http==null&&r.https==null&&r.legacy==null?null:(r.http||0)+(r.https||0)+(r.legacy||0)
    }))
    const sum=k=>rows.reduce((n,r)=>r[k]==null?n:(n??0)+r[k],null)
    const countries=Object.entries(data?.countries||{}).map(([country,count])=>({country,count})).sort((a,b)=>b.count-a.count)
    const total=countries.reduce((n,c)=>n+c.count,0)
    const passed=sum('fwPassed'),dropped=sum('fwDropped')
    const peakShare=Math.max(0,...rows.map(r=>r.droppedPercent??0))
    const shareCeiling=Math.max(10,Math.ceil(peakShare/10)*10)
    const visible=rows.slice().reverse().slice(page*7,page*7+7)
    const meterCoverage=data&&Math.min(100,Math.floor((sum('fwSeconds')||0)*1000/(data.until-data.from))/10)
    const coverage=data&&Math.min(100,Math.round((sum('sampleSeconds')||0)*100/(data.until-data.from)))
    return <section className="network history">
        <div className="split"><h2>Сетевой трафик</h2><div className="range">
            {Object.entries({'24h':'24 ч','7d':'7 дней','30d':'30 дней'}).map(([key,title])=>
                <button key={key} aria-pressed={key===range} onClick={()=>{
                    if(range!==key){pick(key);setPage(0);setData(null);setError(false)}
                }}>{title}</button>)}
        </div></div>
        {error&&<small role="alert">Не удалось обновить сетевую статистику.</small>}
        {!data&&!error&&<small>Загрузка…</small>}
        {data&&!data.updated&&<article>Пока нет данных за этот период.</article>}
        {!!data?.updated&&<>
            <small>{netTime(data.from)} — {netTime(data.until)} МСК · {hourly?'24 завершённых часа':'сегодняшний день неполный'} · замеры сети за {coverage}% периода</small>
            {Date.now()/1000-data.updated>900&&<small role="alert">Сбор задерживается. Последние данные за {netTime(data.updated)} МСК.</small>}
            <div className="cards">
                <Card icon={Inbox} label="Входящий" value={netSize(sum('rx'))} note="Весь интерфейс VDS"/>
                <Card icon={Send} label="Исходящий" color="green" value={netSize(sum('tx'))} note="Весь интерфейс VDS"/>
                <Card icon={Activity} label="Веб-запросы" color="violet" value={sum('requests')} note={'Подозрительные · '+fmt(sum('suspicious'))}/>
                <Card icon={ShieldAlert} label="Отказы SSH" color="amber" value={sum('failed')} note={'Входы · '+fmt(sum('accepted'))}/>
            </div>
            <div className="split"><h2>Входящий трафик через файрвол</h2>
                <small>{passed==null?'За период нет замеров':('Замеры за '+(meterCoverage?fmt(meterCoverage):'<0,1')+'% периода')}</small>
            </div>
            <div className="cards">
                <Card icon={Shield} label="Пропущено" value={fwSize(passed)} color="green" note="После всех правил"/>
                <Card icon={Ban} label="Отброшено" value={fwSize(dropped)} color="amber" note="Включая бессрочные баны"/>
                <Card icon={Activity} label="Новые соединения" value={sum('fwNew')} note="Разрешённые TCP SYN без повторов"/>
                <Card icon={ShieldAlert} label="Доля блокировок" value={formatShare(dropShare(passed,dropped))} color="violet" note="По объёму входящего трафика"/>
            </div>
            <small>Учтены входящие IP-пакеты. Новое TCP-соединение считается по первому разрешённому SYN, даже если клиент не завершил подключение.</small>
            <Trend key={'share-'+range} rows={rows} title="Доля отброшенного трафика" unit="%" bounds={[0,shareCeiling]}
                series={{droppedPercent:'Отброшено'}} formatValue={formatShare}
                formatTime={r=>netTime(r.ts,hourly)+(!hourly&&r.fwSeconds!=null&&r.fwSeconds<86400?' · неполные сутки':'')}
                detail="Нет данных для расчёта доли за период"/>
            <div className="pair" key={range}>
                <Trend rows={rows} title="Файрвол" unit="МБ" series={{allowedMB:'Пропущено',blockedMB:'Отброшено'}}/>
                <Trend rows={rows} title="Новые TCP-соединения" unit="шт." series={{fwNew:'Разрешено'}}/>
                <Trend rows={rows} title="Трафик VDS" unit="МБ" series={{incoming:'Входящий',outgoing:'Исходящий'}}/>
                <Trend rows={rows} title="Веб-запросы" unit="шт." series={{http:'HTTP',https:'HTTPS',suspicious:'Подозрительные'}}/>
                <Trend rows={rows} title="Входы по SSH" unit="попытки" series={{accepted:'Успешные',failed:'Отказы'}}/>
                <Trend rows={rows} title="Отброшено файрволом" unit="пакеты" series={{drops:'В журнале'}}/>
                <Trend rows={rows} title="Блокировки Fail2ban" unit="срабатывания" series={{webBans:'Веб',sshBans:'SSH'}}/>
                <Trend rows={rows} title="Ошибки сервера" unit="ответы 5xx" series={{errors:'HTTP(S)'}}/>
            </div>
            <div className="logins">
                <small>География веб-запросов · {fmt(total)} в журнале с разбивкой по странам</small>
                <CountryShares countries={countries.slice(0,10)} total={total}/>
            </div>
            <small>Страны определены по веб-запросам с GeoIP. Внутренние проверки с localhost исключены. Журнал NFLOG содержит только часть пакетов. Счётчики объёма работают независимо от него. Один IP может вызвать несколько блокировок.</small>
            <div className="split"><small>МСК · прочерк означает отсутствие данных</small>
                {rows.length>7&&<div className="range">
                    <button disabled={!page} onClick={()=>setPage(page-1)}>Назад</button>
                    <small>{page+1} из {Math.ceil(rows.length/7)}</small>
                    <button disabled={(page+1)*7>=rows.length} onClick={()=>setPage(page+1)}>Далее</button>
                </div>}
            </div>
            <div className="range">
                <button aria-pressed={showMeter} onClick={()=>toggleMeter(true)}>Файрвол</button>
                <button aria-pressed={!showMeter} onClick={()=>toggleMeter(false)}>Сеть и сервисы</button>
            </div>
            {showMeter?<Table title={hourly?'Файрвол по часам':'Файрвол по дням'}
                cols={[hourly?'Начало часа':'Дата','Пропущено','Отброшено','Новые TCP','Доля блокировок','Замеры, мин']}
                rows={visible.map(r=>[netTime(r.ts,hourly),fwSize(r.fwPassed),fwSize(r.fwDropped),
                    fmt(r.fwNew),formatShare(r.droppedPercent),r.fwSeconds==null?'—':fmt(Math.round(r.fwSeconds/60))])}/>:<>
            <Table title={hourly?'По часам':'По дням'} cols={[hourly?'Начало часа':'Дата','Входящий','Исходящий','Веб','Подозрит.','Отказы SSH','Пакеты¹','Баны веб','Баны SSH']}
                rows={visible.map(r=>[netTime(r.ts,hourly),netSize(r.rx),netSize(r.tx),
                    ...[r.requests,r.suspicious,r.failed,r.drops,r.webBans,r.sshBans].map(fmt)])}/>
            <small>¹ Отброшенные пакеты по журналу NFLOG. Ранние записи nginx без разделения по протоколам включены только в общее число веб-запросов.</small></>}
        </>}
    </section>
}

function Security({updated}){
    const [page,goPage]=useState(1)
    const [server,selectServer]=useState(false)
    const [blockedOnly,filterBlocks]=useState(false)
    const filtered=!server&&blockedOnly
    function changeFilter(checked){
        notify('')
        fail(false)
        goPage(1)
        filterBlocks(checked)
    }
    const [busy,markBusy]=useState(false),[message,notify]=useState(''),[revision,reload]=useState(0)
    async function banPage(){
        const ips=data.bans.eligible
        if(!ips.length||busy||!window.confirm('Заблокировать бессрочно на всех портах?\n\n'+ips.join('\n')))return
        markBusy(true)
        notify('')
        try{
            const response=await fetch('/admin/api/security/ban?page='+data.page,{
                method:'POST',headers:{'X-Ban-IPs':ips.join(',')},signal:AbortSignal.timeout(12000)})
            if(response.status===409)notify('Список изменился. Проверьте адреса и повторите действие.')
            else{
                if(!response.ok)throw Error()
                const next=await response.json()
                set(next)
                notify('Заблокировано IP — '+ips.length+'.')
            }
        }catch{notify('Не удалось подтвердить блокировку. Проверьте обновлённый список.')}
        finally{markBusy(false);reload(n=>n+1)}
    }
    function switchLog(value){
        notify('')
        if(server===value)return
        goPage(1)
        selectServer(value)
        set(null)
    }
    const [data,set]=useState(null),[error,fail]=useState(false)
    useEffect(()=>{
        const controller=new AbortController()
        fail(false)
        if(busy)return
        fetch('/admin/api/security'+(server?'?errorsPage='+page:filtered?'?blockedPage='+page:page>1?'?page='+page:''),{cache:'no-store',signal:AbortSignal.any([controller.signal,AbortSignal.timeout(12000)])})
            .then(r=>{if(!r.ok)throw Error();return r.json()})
            .then(d=>{if(!controller.signal.aborted){set({...d,filtered});fail(false)}})
            .catch(()=>{if(!controller.signal.aborted)fail(true)})
        return ()=>controller.abort()
    },[updated,page,server,filtered,busy,revision])
    const loading=Boolean(data?.filtered)!==filtered
    if(error&&(!filtered||!data))return <div role="alert">Не удалось загрузить статистику трафика. Нажмите «Обновить».</div>
    if(!data)return <p>Загрузка журнала запросов…</p>
    if(!data.available)return <article>Журнал запросов недоступен.</article>
    const full=data.asOf-data.since>=86400
    const coverage=full?'Полные 24 часа':data.rotated?'Часть суток доступна в журнале':'Идёт накопление данных'
    return <section className="security">
        <small>{coverage} · {incidentTime(data.since)} — {incidentTime(data.asOf)} МСК</small>
        <div className="cards">
            <Card icon={Activity} label="HTTP и HTTPS" value={data.total} note="Включая загрузки админки"/>
            <Card icon={Users} color="violet" label="Уникальные IP" value={fmt(data.unique)+(data.limited?'+':'')} note="За доступный период"/>
            <Card icon={KeyRound} label="Без авторизации" value={fmt(data.authChallenges)} note="401 до ввода логина и пароля"/>
            <Card icon={ShieldAlert} color="amber" label="Подозрительные" value={data.flagged} note={'Ответов 5xx · '+fmt(data.errors)}/>
            <Card icon={Database} color="green" label="Журнал на диске" value={data.bytes<1024?data.bytes+' Б':data.bytes<1048576?Math.ceil(data.bytes/1024)+' КБ':fmt(+(data.bytes/1048576).toFixed(2))+' МБ'} note={data.files+' из 5 файлов · по 5 МБ'}/>
        </div>
        <Traffic data={data}/>
        <div className="logins">
            <div className="range request-tabs">
                <button disabled={busy} aria-pressed={!server} onClick={()=>switchLog(false)}>Подозрительные · {fmt(data.flagged)}</button>
                <button disabled={busy} aria-pressed={server} onClick={()=>switchLog(true)}>Ошибки 5xx · {fmt(data.errors)}</button>
            </div>
            <RequestLog rows={data.recent} server={server} bans={data.bans} onBan={banPage} busy={busy} message={message}
                blockedOnly={filtered} onFilter={changeFilter} loading={loading} filterError={error}/>
            {!loading&&!error&&data.pages>1&&<div className="split">
                <small>Страница {data.page} из {data.pages}</small>
                <div className="range">
                    <button disabled={busy||data.page<=1} onClick={()=>{notify("");goPage(data.page-1)}}>Назад</button>
                    <button disabled={busy||data.page>=data.pages} onClick={()=>{notify("");goPage(data.page+1)}}>Далее</button>
                </div>
            </div>}
            <small>Нажмите на строку, чтобы увидеть подробности. {server?'Ошибки сервера учитываются отдельно.':'Учитываются HTTP 400, отказы входа с переданными учётными данными, 403, 429 и обращения к типовым путям сканирования. Это не доказывает атаку.'}</small>
            {data.limited&&<small>Рейтинг IP ограничен первыми 50 000 адресами.</small>}
            <div className="pair ip-ranking">
                <Table title="Топ-10 IP" cols={['IP-адрес','Страна','Запросы','Блокировка, МСК']}
                    rows={data.ips.map(r=>topIpRow(r,data.ipBlocks?.[r.ip]))}/>
                <CountryShares countries={data.countries} total={data.total}/>
            </div>
            <small>Страна по IP · <a href="https://db-ip.com/" target="_blank" rel="noreferrer">IP Geolocation by DB-IP</a></small>
        </div>
    </section>
}

function SshChart({data,title,failed}){
    const [index,select]=useState(23)
    const values=data.hours.map(h=>failed?h.flagged:h.total-h.flagged)
    const peak=Math.max(1,...values)
    const label=i=>hourLabel(data.hours[i].ts)+'–'+hourLabel(data.hours[i].ts+3600)
    return <article className={failed?'ssh-failed':'ssh-ok'}>
        <h2>{title}</h2>
        <div className="traffic-key"><b>{label(index)} МСК</b><strong>{fmt(values[index])}</strong></div>
        <div className="traffic">{values.map((v,i)=>
            <button key={i} aria-pressed={i===index} aria-label={label(i)+' · '+fmt(v)}
                onClick={()=>select(i)} onFocus={()=>select(i)} onPointerEnter={()=>select(i)}>
                <i style={{height:100*v/peak+'%',minHeight:v?2:0}}/>
            </button>)}</div>
        <div className="traffic-axis">{[0,6,12,18,24].map(i=><small key={i}>{hourLabel(data.since+i*3600)}</small>)}</div>
    </article>
}

const addressForms = new Intl.PluralRules('ru-RU')
function BlockTarget({cidr,size,automatic,banReason}){
    const unit={one:'адрес',few:'адреса',many:'адресов'}[addressForms.select(size)]
    return <span className="request-ip"><bdi>{cidr}</bdi>{automatic&&<BlockedIcon automatic reason={banReason}/>}{size>1&&<small> ({fmt(size)} {unit})</small>}</span>
}

const blocksPerPage=15
const banCategories={
    ports:'Сканирование портов',router:'Панели роутеров',admin:'Сканирование админок',
    vcs:'Поиск файлов VCS',config:'Конфигурационные файлы',vulnerability:'Уязвимости',cgi:'Сканирование CGI',cctv:'Сканирование CCTV',vpn:'Сканирование VPN',
    unknown:'Причина не установлена'
}

function BanRow({title,count,share,children}){
    const [open,toggle]=useState(false)
    const id=useId()
    return <tbody>
        <tr className="ban-category" onClick={()=>toggle(!open)}>
            <td><button type="button" aria-expanded={open} aria-controls={id}>
                <ChevronRight size={16} aria-hidden="true"/>{title}
            </button></td>
            <td>{count}</td>
            <td>{share}</td>
        </tr>
        <tr hidden={!open} id={id} className="ban-breakdown"><td colSpan={3}>
            {children}
        </td></tr>
    </tbody>
}

function BanCategory({group,total}){
    const {key,ips,rules,last}=group
    const share=total?100*ips/total:0
    return <BanRow title={banCategories[key]} count={fmt(ips)}
        share={(share>0&&share<0.05?'<0,1':fmt(Math.round(share*10)/10))+'%'}>
            {rules?<div className="logins web-rules">
                <Table title={banCategories[key]} cols={['Правило','Срабатывания','Заблокировано IP','Последнее, МСК']}
                    rows={[...rules].sort((a,b)=>b.ips-a.ips||b.hits-a.hits).map(r=>
                        [<bdi>{r.rule}</bdi>,fmt(r.hits),fmt(r.ips),r.last?incidentTime(r.last):'—'])}/>
                <small>Срабатывания включают повторные запросы и совпадения до включения автобана.</small>
            </div>:key==='ports'?<div>5 разных портов за 24 часа с одного IP.
                {last&&<small>Последний бан в журнале · {incidentTime(last)} МСК</small>}
            </div>:'В журнале недостаточно данных для определения правила.'}
    </BanRow>
}

function AutobanSummary({data}){
    const stats=data.autoban
    if(!stats?.groups)return <small role="alert">Статистика автобанов недоступна</small>
    return <article className="autoban">
        <h2>Общая эффективность автобана</h2>
        <table className="ban-totals" aria-label="Общая эффективность автобана">
            <thead><tr><th>Категория</th><th>IP</th><th>Доля</th></tr></thead>
            {stats.groups.map(g=><BanCategory key={g.key} group={g} total={stats.total}/>)}
            <DistributedBlocks data={data}/>
            <tfoot><tr><td>Всего</td><td>{fmt(stats.total)}</td><td>{stats.total?'100%':'0%'}</td></tr></tfoot>
        </table>
        <small>В итог и доли входят только индивидуальные автобаны IP.</small>
    </article>
}

function DistributedBlocks({data}){
    const rows=(data.subnets||[]).filter(n=>n.banReason==='distributed').sort((a,b)=>b.bannedAt-a.bannedAt)
    const unit={one:'подсеть',few:'подсети',many:'подсетей'}[addressForms.select(rows.length)]
    return <BanRow title="Распределённое сканирование" share="—"
        count={data.fullRulesUnavailable?'—':fmt(rows.length)+' '+unit}>
        <div className="logins web-rules">
            <small>4 разных IP из одной /24 получили автобан за 24 часа. Подсеть заблокирована бессрочно на всех портах.</small>
            {data.fullRulesUnavailable?<small>Нет данных файрвола</small>:
                <Table title="Бессрочные блокировки подсетей" cols={['Подсеть','Страна','Блокировка, МСК','Порты']}
                    rows={rows.map(n=>[<bdi>{n.cidr}</bdi>,<Country code={n.country}/>,incidentTime(n.bannedAt),'Все порты'])}
                    empty="По этому правилу подсетей пока нет"/>}
        </div>
    </BanRow>
}

const moscowDateTime=new Intl.DateTimeFormat('ru-RU',{
    timeZone:'Europe/Moscow',day:'2-digit',month:'2-digit',year:'numeric',
    hour:'2-digit',minute:'2-digit',second:'2-digit'
})
function DroppedPackets({packets,lastPacket}){
    if(!(packets>0))return fmt(packets)
    const text=lastPacket?'Последний пакет · '+moscowDateTime.format(lastPacket*1000)+' МСК':
        'Время последнего пакета ещё не зафиксировано'
    return <span className="packet-count"><DetailTip text={text}>{fmt(packets)}</DetailTip></span>
}

function PermanentBlocks({data}){
    const [filter,setFilter]=useState('all')
    const [page,setPage]=useState(1)
    const networks=[],hosts=[]
    for(const rule of data.subnets||[]){
        if(rule.size>1) networks.push(rule)
        else hosts.push(rule)
    }
    const rules=filter==='networks'?networks:filter==='hosts'?hosts:[...networks,...hosts]
    const filters=[['all','Все',networks.length+hosts.length],['networks','Подсети',networks.length],['hosts','IP-адреса',hosts.length]]
    const empty=filter==='networks'?'Нет заблокированных подсетей':filter==='hosts'?'Нет отдельно заблокированных IP-адресов':'Бессрочных блокировок нет'
    const panel=useRef(null)
    const pages=Math.max(1,Math.ceil(rules.length/blocksPerPage))
    const current=Math.min(page,pages)
    useEffect(()=>{if(page>pages)setPage(pages)},[page,pages])
    const start=(current-1)*blocksPerPage
    const visible=rules.slice(start,start+blocksPerPage)
    function move(next){
        setPage(next)
        if(panel.current.getBoundingClientRect().top<0)panel.current.scrollIntoView({block:'start'})
    }
    const pager=pages>1&&<div className="split">
        <small aria-live="polite">{start+1}–{start+visible.length} из {fmt(rules.length)}</small>
        <div className="range">
            <button disabled={current===1} onClick={()=>move(current-1)}>Назад</button>
            <select aria-label="Страница бессрочных блокировок" value={current} onChange={e=>move(Number(e.target.value))}>
                {Array.from({length:pages},(_,i)=><option key={i} value={i+1}>{i+1} из {pages}</option>)}
            </select>
            <button disabled={current===pages} onClick={()=>move(current+1)}>Далее</button>
        </div>
    </div>
    return <div className="logins ssh-networks" ref={panel}>
        {data.fullRulesUnavailable&&<small role="alert">Нет данных о блокировках на всех портах.</small>}
        {data.sshRulesUnavailable&&<small role="alert">Нет данных о правилах только для SSH.</small>}
        <div className="split block-toolbar">
            {data.subnets&&<div className="range block-filters" role="group" aria-label="Тип бессрочной блокировки">
                {filters.map(([key,label,count])=><button key={key} aria-pressed={filter===key}
                    onClick={()=>{setFilter(key);setPage(1)}}>{label} <span>({fmt(count)})</span></button>)}
            </div>}
            {pager}
        </div>
        <Table key={filter+current} title="Бессрочные блокировки" cols={['Подсеть или IP','Страна','Порты','Отброшено пакетов']}
            rows={visible.map(n=>[<BlockTarget cidr={n.cidr} size={n.size} automatic={n.automatic||n.banReason==='distributed'} banReason={n.banReason}/>,<Country code={n.country}/>,n.allPorts?'Все порты':'TCP/22',<DroppedPackets key={n.cidr} packets={n.packets} lastPacket={n.lastPacket}/>])}
            empty={data.subnets==null||data.fullRulesUnavailable||data.sshRulesUnavailable?'Данные nftables неполные':empty}/>
        {pager}
        {!!rules.length&&<small>Пакеты с момента загрузки правила. Прочерк означает, что отдельного счётчика для адреса нет.</small>}
    </div>
}

function Firewall({report,error}){
    const [selected,select]=useState(23)
    const data=report.firewall
    if(!data)return <article>Данные файрвола недоступны</article>
    const {hours,logged,ports,sources,countries}=data
    const peak=Math.max(1,...hours.map(h=>h.total||0))
    const label=h=>hourLabel(h.ts)+'–'+hourLabel(h.ts+3600)
    const value=h=>h.total==null?'Нет замеров':fmt(h.total)
    const active=hours[selected]
    return <section className="ssh firewall">
        <small>Входящий трафик · {incidentTime(report.asOf)} МСК · Сбор раз в 2 минуты</small>
        {(error||Date.now()/1000-report.asOf>300)&&<div role="alert">Сводка устарела. Показаны последние доступные данные.</div>}
        <div className="cards">
            <Card icon={ShieldAlert} label="Отброшено" value={data.total} note="С загрузки входных правил"/>
            <Card icon={Activity} label="За период" color="amber" value={hours.some(h=>h.total!=null)?hours.reduce((n,h)=>n+(h.total||0),0):null} note={'По замерам с '+incidentTime(data.since)+' МСК'}/>
            <Card icon={LayoutGrid} label="В журнале" color="violet" value={logged} note="Выборка TCP и UDP за 24 часа"/>
            <Card icon={Server} label="Частый порт" color="green" value={ports?.[0]?.[0]} note={ports?.length?[ports[0][2],fmt(ports[0][1])+' пак.'].filter(Boolean).join(' · '):'Нет записей'}/>
        </div>
        <article>
            <div className="split"><h2>Отброшенные пакеты · 24 часа</h2><small>МСК</small></div>
            <div className="traffic-key"><b>{label(active)}</b><strong>{value(active)}</strong></div>
            <div className="traffic">{hours.map((h,i)=>
                <button key={i} aria-pressed={i===selected} aria-label={label(h)+' · '+value(h)}
                    disabled={h.total==null} onClick={()=>select(i)} onFocus={()=>select(i)} onPointerEnter={()=>select(i)}>
                    <i style={{height:100*h.total/peak+'%',minHeight:h.total?2:0}}/>
                </button>)}</div>
            <div className="traffic-axis">{[0,6,12,18,24].map(i=><small key={i}>{hourLabel(hours[0].ts+i*3600)}</small>)}</div>
            <small>Серые интервалы без замеров. График учитывает DROP основной цепочки. Блокировки SSH показаны отдельно.</small>
        </article>
        <div className="logins">
            <h2>Выборка из журнала · 24 часа</h2>
            <small>Частота записи ограничена. Доля страны рассчитана от всех пакетов в выборке. Сервис указан по порту назначения и протоколу. Совпадение не означает, что он запущен.</small>
            {data.limited&&<small>Статистика IP и стран ограничена 20 000 адресами.</small>}
            {logged==null?<div role="alert">Журнал недоступен</div>:!logged?<article>Записей пока нет</article>:<>
                <div className="pair">
                    <Table title="Топ-10 портов по отброшенным пакетам" cols={['Порт','Сервис','Отброшено']} rows={ports.map(([key,n,name])=>[key,name||'—',fmt(n)])}/>
                    <Table title="Топ-10 стран по отброшенным пакетам" cols={['Страна','Уникальные IP','Отброшено','Доля']}
                        rows={countries.map(([code,n,unique])=>[
                            <Country code={code}/>,fmt(unique),fmt(n),
                            100*n/logged<0.01?'<0,01%':fmt(+(100*n/logged).toFixed(2))+'%'
                        ])}/>
                </div>
                {report.fullRulesUnavailable&&<small>Статус блокировки IP на всех портах недоступен.</small>}
                <Table title="Топ-10 IP по отброшенным пакетам" cols={['IP-адрес','Страна','Отброшено','Последний пакет, МСК']}
                    rows={sources.map(r=>[<span className="request-ip"><bdi>{r.ip}</bdi>{r.allPorts&&<BlockedIcon automatic={r.automatic} reason={r.banReason}/>}</span>,<Country code={r.country}/>,fmt(r.count),r.last?incidentTime(r.last):'—'])}/>
                <small>Последняя запись · {incidentTime(data.latest)} МСК · Геолокация <a href="https://db-ip.com/" target="_blank" rel="noreferrer">DB-IP</a></small>
            </>}
        </div>
    </section>
}

const jailNames={'sshd':'Быстрый перебор','sshd-slow':'Медленный перебор'}

function banDescription({count,duration}){
    const ordinal=['','Первая','Вторая','Третья','Четвёртая','Пятая'][count]
    const title=ordinal?ordinal+' блокировка':count?count+'-я блокировка':'Блокировка'
    const term=({28800:'8 часов',86400:'24 часа',259200:'3 дня',604800:'7 дней'})[duration]
    return duration?title+' на '+(term||formatDowntime(duration)):title+' · длительность неизвестна'
}

function BanDetail({ban}){
    return <DetailTip text={banDescription(ban)}>
        <b className="ssh-ban">{jailNames[ban.jail]||'Блокировка'} <Info size={14} aria-hidden="true"/></b>
        <span>{ban.until?'до '+incidentTime(ban.until)+' МСК':'Срок неизвестен'}</span>
    </DetailTip>
}

function DetailTip({label,text,children,clickOnly=false}){
    const [open,show]=useState(false)
    const id=useId(),target=useRef(null)
    useLayoutEffect(()=>{
        if(!open)return
        const tip=target.current.querySelector('[role=tooltip]')
        const place=()=>{
            tip.style.transform=''
            const {left,right}=tip.getBoundingClientRect()
            if(clickOnly)tip.classList.toggle('below',target.current.getBoundingClientRect().top<tip.offsetHeight+8)
            const offset=Math.max(8-left,Math.min(0,document.documentElement.clientWidth-8-right))
            tip.style.transform='translateX('+offset+'px)'
        }
        place()
        window.addEventListener('resize',place)
        return ()=>window.removeEventListener('resize',place)
    },[open,text,label,clickOnly])
    useEffect(()=>{
        if(!open)return
        const outside=e=>{if(!target.current?.contains(e.target))show(false)}
        const escape=e=>{if(e.key==='Escape')show(false)}
        document.addEventListener('pointerdown',outside)
        document.addEventListener('keydown',escape)
        return ()=>{
            document.removeEventListener('pointerdown',outside)
            document.removeEventListener('keydown',escape)
        }
    },[open])
    return <span className="ban-detail" ref={target}
        onPointerEnter={e=>{if(!clickOnly&&e.pointerType==='mouse')show(true)}}
        onPointerLeave={e=>{if(!clickOnly&&e.pointerType==='mouse')show(false)}}>
        <button type="button" className="ban-trigger" aria-label={label} aria-describedby={id}
            aria-expanded={clickOnly?open:undefined}
            onFocus={e=>{if(!clickOnly&&e.target.matches(':focus-visible'))show(true)}} onBlur={()=>show(false)}
            onClick={e=>{e.stopPropagation();show(!open)}}>
            {children}
        </button>
        <span role="tooltip" id={id} hidden={!open}>{text||label}</span>
    </span>
}

function SshBan({row,offline}){
    const permanent=row.allPorts?'Все порты · бессрочно':row.subnet?'По подсети '+row.subnet:null
    if(!permanent&&!row.banned)return offline?'Нет полных данных':'Нет бана Fail2ban'
    const bans=row.bans??(row.banned?[{until:row.bannedUntil,count:row.banCount}]:[])
    return <span className="ssh-bans">
        {permanent&&<b className="ssh-ban">{permanent}</b>}
        {bans.map(b=><BanDetail key={row.ip+'-'+b.jail} ban={b}/>)}
    </span>
}

function SecurityReport({updated,tab}){
    const [data,set]=useState(null),[error,fail]=useState(false)
    const [filter,choose]=useState('all'),[page,move]=useState(1)
    useEffect(()=>{
        const controller=new AbortController()
        fetch('/admin/api/security?ssh=1',{cache:'no-store',signal:AbortSignal.any([controller.signal,AbortSignal.timeout(10000)])})
            .then(r=>r.ok?r.json():Promise.reject())
            .then(d=>{if(!controller.signal.aborted){set(d);fail(false)}})
            .catch(()=>{if(!controller.signal.aborted)fail(true)})
        return ()=>controller.abort()
    },[updated])
    if(!data?.hours)return <article>{error||data?'Сводка недоступна':'Загрузка сводки…'}</article>
    if(tab==='#blocks')return <section className="ssh">
        <small>Данные на {incidentTime(data.asOf)} МСК · Сбор раз в 2 минуты</small>
        {(error||Date.now()/1000-data.asOf>300)&&<div role="alert">Сводка устарела. Показаны последние доступные данные.</div>}
        <AutobanSummary data={data}/>
        <PermanentBlocks data={data}/>
    </section>
    if(tab==='#firewall')return <Firewall report={data} error={error}/>
    const sources=data.sources.filter(r=>filter==='all'||(filter==='blocked'?(r.banned||r.subnet):r.accepted>0))
    const pages=Math.max(1,Math.ceil(sources.length/7)),current=Math.min(page,pages)
    const missing=Object.keys(data.jails||{}).filter(key=>data.jails[key]==null)
    const offline=data.blocked==null||missing.length>0
    const partial=offline&&data.blocked!=null
    return <section className="ssh">
        <small>Последние 24 часа · {incidentTime(data.since)} — {incidentTime(data.asOf)} МСК · Сбор раз в 2 минуты</small>
        {(error||Date.now()/1000-data.asOf>300)&&<div role="alert">Сводка устарела. Показаны последние доступные данные.</div>}
        {offline&&<div role="alert">Нет данных по {missing.join(', ')||'Fail2ban'}. {partial&&'Показаны только известные блокировки.'}</div>}
        <div className="cards">
            <Card icon={ShieldAlert} color="amber" label="Отказы" value={data.failed} note="Неудачные попытки"/>
            <Card icon={KeyRound} color="green" label="Успешные входы" value={data.accepted} note="Включая автоматизацию"/>
            <Card icon={Users} label="IP-адреса" value={fmt(data.sources.length)+(data.truncated?'+':'')} note="Входы и блокировки"/>
            <Card icon={Server} color="violet" label="Баны Fail2ban" value={partial?'≥ '+fmt(data.blocked):data.blocked} note="Уникальные IP под баном"/>
        </div>
        {data.jails&&<div className="ssh-rules">
            <span><b>Быстрый перебор · {fmt(data.jails.sshd)} IP</b><small>5 отказов за 10 минут · бан от 8 часов до 7 дней</small></span>
            <span><b>Медленный перебор · {fmt(data.jails['sshd-slow'])} IP</b><small>10 отказов за 24 часа · бан на 7 дней</small></span>
            <small>В общем числе каждый IP учитывается один раз.</small>
        </div>}
        <div className="pair">
            <SshChart data={data} title="Отказы по часам" failed/>
            <SshChart data={data} title="Успешные входы по часам"/>
        </div>
        <div className="logins">
            <div className="range request-tabs">{[['all','Все IP'],['accepted','Успешные входы'],['blocked','Заблокированные']].map(([key,title])=>
                <button key={key} aria-pressed={filter===key} onClick={()=>{choose(key);move(1)}}>{title}</button>)}</div>
            {data.truncated&&<small>Показана часть адресов. Итоги включают все попытки.</small>}
            <Table title="Источники SSH" cols={['IP-адрес','Страна','Отказы','Входы','Последняя попытка, МСК','Блокировка']}
                rows={sources.slice((current-1)*7,current*7).map(r=>[<span className="request-ip"><bdi>{r.ip}</bdi>{r.automatic&&<BlockedIcon automatic reason={r.banReason}/>}</span>,<Country code={r.country}/>,fmt(r.failed),fmt(r.accepted),
                    r.last?incidentTime(r.last):'—',<SshBan row={r} offline={offline}/>])}
                empty={filter==='blocked'?(offline?'Нет данных Fail2ban':'Нет известных заблокированных IP'):'Нет попыток за этот период'}/>
            {pages>1&&<div className="split"><small>Страница {current} из {pages}</small>
                <div className="range"><button disabled={current===1} onClick={()=>move(current-1)}>Назад</button>
                <button disabled={current===pages} onClick={()=>move(current+1)}>Далее</button></div></div>}
            <small>Страна определена по IP · <a href="https://db-ip.com/" target="_blank" rel="noreferrer">DB-IP</a></small>
        </div>
    </section>
}

function App(){
    const [tab,setTab]=useState(currentTab)
    const [securityTab,showSecurity]=useState(location.hash)
    const [days,period]=useState(7),[data,set]=useState(null),[error,fail]=useState(''),[busy,wait]=useState(false)
    const loading=useRef(false)
    function go(n){setTab(n);location.hash=sections[n];window.scrollTo(0,0)}
    async function refresh(){
        if(loading.current)return
        loading.current=true;wait(true)
        try{
            const r=await fetch('/admin/api/stats',{cache:'no-store',signal:AbortSignal.timeout(15000)})
            if(!r.ok)throw Error()
            set(await r.json());fail('')
        }catch{fail('Не удалось обновить статистику.')}
        finally{loading.current=false;wait(false)}
    }
    useEffect(()=>{refresh();const id=setInterval(refresh,60000)
        window.onhashchange=()=>{setTab(currentTab());showSecurity(location.hash)}
        return ()=>clearInterval(id)},[])
    return <><header><div className="nav"><div className="brand"><span><Activity size={23} strokeWidth={2.6}/></span>TickerPing</div>
        <nav>{tabs.map(([text,Icon],i)=><button key={i} onClick={()=>go(i)} aria-current={tab===i?'page':undefined}><Icon size={17}/>{text}</button>)}</nav>
        <div className="admin">Администратор<span>А</span></div></div></header>
        <main><div className="heading"><div><h1>{tabs[tab][0]}</h1>
            <small>{data?'Обновлено в '+time(data.health.time)+' МСК':'Загрузка статистики…'}</small></div>
            <div className="tools">{tab<3&&<div className="range"><CalendarDays size={16}/>{[7,14,30].map(n=><button key={n} aria-pressed={days===n} onClick={()=>period(n)}>{n} дн.</button>)}</div>}
            <button aria-label="Обновить" title="Обновить" className="refresh" disabled={busy} onClick={refresh}><RefreshCw size={17}/></button></div>
        </div>{error&&<div role="alert">{error} <button onClick={refresh}>Повторить</button></div>}
        {tab===5?<section>
            <div className="range security-menu">
                <button aria-pressed={securityTab==='#security'} onClick={()=>go(5)}>Трафик HTTP(S)</button>
                <button aria-pressed={securityTab==='#logins'} onClick={()=>{location.hash='logins'}}>Неудачные входы</button>
                <button aria-pressed={securityTab==='#ssh'} onClick={()=>{location.hash='ssh'}}>Безопасность SSH</button>
                <button aria-pressed={securityTab==='#firewall'} onClick={()=>{location.hash='firewall'}}>Файрвол</button>
                <button aria-pressed={securityTab==='#traffic'} onClick={()=>{location.hash='traffic'}}>Сетевой трафик</button>
                <button aria-pressed={securityTab==='#blocks'} onClick={()=>{location.hash='blocks'}}>Блокировки</button>
            </div>
            {securityTab==='#traffic'?<NetworkTraffic updated={data?.health.time}/>:reportTabs.includes(securityTab)?<SecurityReport tab={securityTab} updated={data?.health.time}/>:securityTab==='#logins'?<LoginFailures updated={data?.health.time}/>:<Security updated={data?.health.time}/>}
        </section>:data&&<Page key={tab} data={data} tab={tab} days={days} go={go}/>}
        <footer><span>TickerPing · Telegram</span>Автообновление раз в минуту</footer></main></>
}
createRoot(document.getElementById('root')).render(<App/>)
