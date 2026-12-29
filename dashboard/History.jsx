import {useEffect,useState} from 'react'

const ranges={'1h':'1 ч','6h':'6 ч','24h':'24 ч','7d':'7 дн.','30d':'30 дн.'}
const colors=['#245fe4','#028673','#bf580b']
const display=n=>n==null?'—':n.toLocaleString('ru-RU',{maximumFractionDigits:3})
const stamp=(ts,day=false,clock=true)=>new Date(ts*1000).toLocaleString('ru-RU',{
    timeZone:'Europe/Moscow',...(day?{day:'2-digit',month:'2-digit'}:{}),
    ...(clock?{hour:'2-digit',minute:'2-digit'}:{})
})

export function Trend({rows,title,unit,series,bounds,detail,formatValue=display,formatTime,children}){
    const [cursor,setCursor]=useState(null)
    const keys=Object.keys(series)
    const values=rows.flatMap(row=>keys.map(k=>row[k])).filter(Number.isFinite)
    const [low,high]=bounds??[Math.min(...values),Math.max(...values)]
    const padding=high===low?Math.max(0.01,Math.abs(high)*0.01):0
    const min=low-padding, max=high+padding
    const x=i=>i*400/(rows.length-1)
    const y=v=>115-110*(v-min)/(max-min)
    const index=cursor??rows.findLastIndex(r=>keys.some(k=>r[k]!=null))
    const row=rows[index]
    const label=row&&formatTime?.(row)
    const long=rows.at(-1).ts-rows[0].ts>86400
    function select(e){
        const rect=e.currentTarget.getBoundingClientRect()
        setCursor(Math.max(0,Math.min(rows.length-1,Math.round((e.clientX-rect.left)/rect.width*(rows.length-1)))))
    }
    return <article className="trend">
        <h2>{title} · {unit}</h2>
        {children}
        {!values.length?<div className="noSamples">{detail||'Нет замеров за период'}</div>:<>
            <div className="readout">{keys.map((k,j)=><b key={k} style={{color:colors[j]}}>{series[k]} {formatValue(row?.[k])}</b>)}
                <small>{row&&(label??stamp(row.sample??row.ts,true))}</small></div>
            <div className="timeline" role="slider" aria-label={title} aria-valuemin={0} aria-valuemax={rows.length-1}
                aria-valuenow={index} aria-valuetext={row&&(label??stamp(row.ts,true))+' '+keys.map(k=>formatValue(row[k])).join(', ')}
                tabIndex={0} onPointerDown={select} onPointerMove={select} onPointerLeave={e=>{if(e.pointerType==='mouse')setCursor(null)}}
                onKeyDown={e=>{if(e.key==='ArrowLeft'||e.key==='ArrowRight')setCursor(Math.max(0,Math.min(rows.length-1,index+(e.key==='ArrowLeft'?-1:1))))}}>
                <svg viewBox="0 0 400 120" preserveAspectRatio="none">
                    {[5,60,115].map(v=><path key={v} d={'M0 '+v+'H400'} stroke="#dce4ef" strokeDasharray="4 3"/>)}
                    {keys.map((key,j)=><path key={key} fill="none" stroke={colors[j]} strokeWidth={2} vectorEffect="non-scaling-stroke"
                        d={rows.map((r,i)=>r[key]==null?'':(rows[i-1]?.[key]==null?'M':'L')+x(i)+' '+y(r[key])).join(' ')}/>)}
                    {cursor!=null&&<path d={'M'+x(index)+' 0v120'} stroke="#8a99b6"/>}
                </svg>
                {keys.map((k,j)=>rows.map((r,i)=>r[k]!=null&&(i===index||(rows[i-1]?.[k]==null&&rows[i+1]?.[k]==null))?
                    <i key={k+i} style={{left:x(i)/4+'%',top:y(r[k])/1.2+'%',background:colors[j]}}/>:null))}
                {[max,(max+min)/2,min].map((v,i)=><span key={i} style={{top:(5+i*55)/1.2+'%'}}>{display(v)}</span>)}
                <div>{[0,Math.floor(rows.length/2),rows.length-1].map(i=><small key={i}>{stamp(rows[i].ts,long,!long)}</small>)}</div>
            </div></>}
    </article>
}

function Graphs({data}){
    const {points,start,end,step,dbChange24h}=data
    const samples=new Map(points.map(p=>[p.ts,p]))
    const rows=[]
    for(let ts=start-start%step;ts<=end;ts+=step){
        const p=samples.get(ts)
        const row={ts,...p}
        for(const key of ['db','ram','swap'])if(row[key]!=null)row[key]/=1e6
        rows.push(row)
    }
    return <>
        <small>МСК · интервал {step/60} мин · {points.length?'данные с '+stamp(points[0].sample,true):'ожидаем первый замер'}</small>
        <div className="pair">
            <Trend rows={rows} title="CPU сервера" unit="%" series={{cpu:'CPU'}} bounds={[0,100]}/>
            <Trend rows={rows} title="Память сервера" unit="МБ" series={{ram:'RAM',swap:'SWAP'}}/>
            <Trend rows={rows} title="PostgreSQL" unit="МБ" series={{db:'Размер'}}>
                <small className="db-change">За последние 24 ч · {dbChange24h==null?'недостаточно данных':
                    (dbChange24h>0?'+':'')+display(dbChange24h/1e6)+' МБ'}</small>
            </Trend>
            <Trend rows={rows} title="HikariCP" unit="соединения" series={{active:'Пик активных'}}/>
            <Trend rows={rows} title="Caffeine" unit="%" series={{cache:'Доля попаданий'}} bounds={[0,100]} detail="Нет обращений к кэшу рейтингов"/>
        </div>
        <small>Пустые интервалы означают отсутствие данных.</small>
    </>
}

export default function History({updated}){
    const [period,setPeriod]=useState('1h')
    const [data,setData]=useState(null)
    const [error,setError]=useState(false)
    useEffect(()=>{
        const controller=new AbortController()
        const timer=setTimeout(()=>controller.abort('timeout'),12000)
        fetch('/admin/api/stats?history='+period,{cache:'no-store',signal:controller.signal})
            .then(r=>{if(!r.ok)throw Error();return r.json()})
            .then(d=>{if(!controller.signal.aborted){setData(d);setError(false)}})
            .catch(()=>{if(controller.signal.reason!=='cleanup')setError(true)})
            .finally(()=>clearTimeout(timer))
        return ()=>{clearTimeout(timer);controller.abort('cleanup')}
    },[period,updated])
    return <section className="history">
        <div className="split"><h2>История метрик</h2><div className="range">
            {Object.entries(ranges).map(([k,label])=><button key={k} aria-pressed={k===period}
                onClick={()=>{if(k!==period){setData(null);setPeriod(k);setError(false)}}}>{label}</button>)}
        </div></div>
        {error?<small>Не удалось обновить историю. Нажмите кнопку обновления.</small>:!data&&<small>Загрузка…</small>}
        {data&&<Graphs data={data}/>}
    </section>
}
