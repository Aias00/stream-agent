const node=(tag,text)=>{const n=document.createElement(tag);if(text!==undefined)n.textContent=text;return n;};
const fmt=x=>typeof x==='number'?new Intl.NumberFormat('zh-CN').format(Math.round(x)):'—';
export function installAnalytics(api,active){
 const root=document.getElementById('analytics');let generation=0;
 async function load(){
  const id=++generation,repo=root.querySelector('select')?.value||'';
  try{
   const data=await api('/analytics'+(repo?'?repository='+encodeURIComponent(repo):''));
   if(id!==generation||!active())return;
   const head=node('div');head.className='panel-heading';const title=node('div');title.append(node('h2','运营分析'),node('p','全历史缓存快照 · 查看不会调用模型或刷新用量'));head.append(title);
   const controls=node('div'),select=node('select');select.setAttribute('aria-label','统计仓库');const all=node('option','全部仓库');all.value='';select.append(all);for(const name of data.repositories){const option=node('option',name);option.value=name;select.append(option);}select.value=repo;select.onchange=load;
   const refresh=node('button','刷新统计');refresh.className='secondary';refresh.onclick=load;controls.append(select,refresh);head.append(controls);
   const cards=node('div');cards.className='stats';
   for(const [label,value] of [['已知输入 tokens',data.usage.known_input_tokens],['已知输出 tokens',data.usage.known_output_tokens],['后续重试已知 tokens',data.retry_usage.known_total_tokens],['缺失计量调用',data.usage.missing_usage_calls],['当前版本已发布',data.current_head_published_items],['业务项',data.items_count]]){const card=node('div');card.className='stat';card.append(node('span',label),node('strong',fmt(value)));cards.append(card);}
   const notes=node('p');notes.className='usage-note';notes.textContent=`统计 ${fmt(data.usage.unique_tasks)} 个唯一任务；${fmt(data.usage.uncached_tasks)} 个任务未缓存。${data.usage.complete?'用量完整。':'计量不完整，已知值仅是下限，缺失不记零。'} 重试量仅含后续尝试；每项累计包含已记录的首次失败。`;
   const states=node('p');states.className='subtle';states.textContent='最新业务状态：'+Object.entries(data.latest_item_states).map(([k,v])=>k+' '+v).join(' · ');
   const table=node('table');table.className='analytics-table';const thead=node('thead'),tr=node('tr');for(const text of ['业务项','状态 / 结论','已知累计 tokens','后续重试 tokens','计量','当前版本交付'])tr.append(node('th',text));thead.append(tr);table.append(thead);const body=node('tbody');
   for(const item of data.rankings){const row=node('tr'),cell=node('td'),a=node('a',item.repository+' #'+item.number);a.href='https://github.com/'+item.repository+'/'+(item.kind==='ISSUE'?'issues':'pull')+'/'+item.number;a.target='_blank';a.rel='noopener noreferrer';cell.append(a);row.append(cell,node('td',item.latest_state+' / '+(item.latest_verdict||'无结论')),node('td',fmt(item.usage.known_total_tokens)),node('td',fmt(item.retry_usage.known_total_tokens)),node('td',item.usage.complete?'完整':'缺失 / 下限'),node('td',item.current_delivery?item.current_delivery.state+' · '+item.current_delivery.action:'无当前版本回执'));body.append(row);}
   table.append(body);const scroll=node('div');scroll.className='analytics-scroll';scroll.append(table);
   const caption=node('p','按已知累计 tokens 排名前十；包含历史重新分析。未引入金额估算；分析完成不代表 GitHub 发布成功。');caption.className='subtle';root.replaceChildren(head,cards,notes,states,scroll,caption);
  }catch{if(active())root.replaceChildren(node('p','统计暂不可用，请刷新页面重试。'));}
 }
 return {load,clear(){generation++;root.replaceChildren();}};
}
