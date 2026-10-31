import {test} from 'node:test';
import assert from 'node:assert/strict';
import {DurableClient} from '../src/main/resources/static/durable-client.js';

for(const [status,message] of [[409,'该 Agent 已停用'],[401,'登录已过期或无效'],[403,'你没有使用该 Agent 的权限'],[404,'该 Agent 不存在'],[503,'暂时无法创建对话']]) {
  for(const existing of [false,true])test(`session creation ${status}, existing=${existing}`,async()=>{
    const client=new DurableClient({});
    const original={credentials:{session_id:'original'},pending:[{text:'keep me'}]};
    client.state=existing?original:null;
    client.request=async()=>({response:{ok:false,status},data:{}});
    await assert.rejects(client.createCredentials(),error=>{
      assert.ok(error.message.includes(message));
      assert.equal(error.message.includes('当前会话已保留'),existing);
      if(status!==401)assert.ok(!error.message.includes('登录'));
      return true;
    });
    assert.equal(client.state,existing?original:null);
  });
}
