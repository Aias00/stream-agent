// Secrets remain in page memory. A new fragment replaces the complete validation context.
let secret='',generation=0,action=null,busy=false;
const form=document.querySelector('#invite-form'),status=document.querySelector('#invite-status'),error=document.querySelector('#invite-error'),target=document.querySelector('#invite-target');
const password=document.querySelector('#invite-password'),confirm=document.querySelector('#invite-confirm'),fields=form.querySelector('fieldset');
function failure(reason){error.hidden=false;error.textContent=reason;}
async function request(path,body,signal){
  const deadline=new AbortController(),abort=()=>deadline.abort(),timer=setTimeout(abort,10000);signal.addEventListener('abort',abort,{once:true});if(signal.aborted)abort();
  try {
    const response=await fetch('/api/login/invitation'+path,{method:'POST',credentials:'same-origin',cache:'no-store',headers:{'Content-Type':'application/json'},body:JSON.stringify(body),signal:deadline.signal});
    const result=await response.json().catch(()=>({}));
    if(!response.ok)throw new Error(response.status>=500?'服务暂时不可用，请稍后重试。':response.status===429?'尝试过于频繁，请稍后重试。':result.error==='invalid_login_request'?'请检查密码格式，长度为 15–128 个字符。':'邀请无效、已使用、已过期或授权已变更，请联系管理员重新生成。');
    return result;
  }finally{clearTimeout(timer);signal.removeEventListener('abort',abort);}
}
async function activate(){
  action?.abort();action=new AbortController();const signal=action.signal,current=++generation;
  secret=location.hash.slice(1);history.replaceState(null,'',location.pathname+location.search);
  busy=false;fields.disabled=false;password.value='';confirm.value='';form.hidden=true;error.hidden=true;target.textContent='';document.querySelector('#invite-success').hidden=true;status.textContent='正在验证邀请…';
  const token=secret;
  try {
    if(!/^[A-Za-z0-9_-]{43}$/.test(token))throw new Error('邀请链接不完整，请联系管理员重新生成。');
    const value=await request('',{token},signal);if(current!==generation)return;
    target.textContent=`租户：${value.tenant} · 登录名：${value.loginName} · ${value.displayName}`;status.textContent='请设置仅由你掌握的密码。';form.hidden=false;
  }catch(reason){if(current===generation){failure(reason.message);status.textContent='未完成邀请验证。';}}
}
form.addEventListener('submit',async event=>{
  event.preventDefault();if(busy||!secret||form.hidden)return;
  const value=password.value;if(value!==confirm.value||Array.from(value).length<15||Array.from(value).length>128){failure('两次密码须一致，长度为 15–128 个字符。');return;}
  const current=generation,token=secret,signal=action.signal;password.value='';confirm.value='';busy=true;fields.disabled=true;error.hidden=true;
  try {await request('/accept',{token,password:value},signal);if(current!==generation)return;secret='';form.hidden=true;status.textContent='邀请已接受。';document.querySelector('#invite-success').hidden=false;}
  catch(reason){if(current===generation)failure(reason.message);}
  finally{if(current===generation){busy=false;fields.disabled=false;}}
});
window.addEventListener('hashchange',activate);
activate();
