import {test,expect} from '@playwright/test';
import {DurableClient} from '../src/main/resources/static/durable-client.js';
function fixture() {
  const client=new DurableClient({});client.state={credentials:{session_id:'source'},pending:[]};client.conversations=[{id:'target',title:'Remote conversation',created_at:1,updated_at:2,run_count:3}];
  client.cachedConversation=async()=>null;client.change=async update=>{client.state=update(client.state);};client.activateConversation=async(id,{state})=>{client.state=state;};return client;
}
const restored=body=>({credentials:{session_id:'target',resume_token:body.resume_token,client_stream_id:body.client_stream_id},server_seq:55,expected_client_seq:8,next_before:4,runs:[{run_id:'run',status:'COMPLETED',input_text:'user message',output_text:'answer',output_seq:7}]});
test('account restore never overwrites pending local commands',async()=>{
 const client=fixture();client.cachedConversation=async()=>({pending:[{command_id:'not-confirmed'}]});let requests=0;client.accountHistoryRequest=async()=>{requests++;};
 await expect(client.restoreConversation('target',new AbortController().signal)).rejects.toThrow('未确认消息');expect(requests).toBe(0);
});
test('ambiguous restore preserves its candidate and retries identical credentials without creating runs',async()=>{
 const client=fixture(),requests=[];let reads=0;
 client.accountHistoryRequest=async(path,options)=>{if(path.endsWith('/history')){reads++;return {connection_epoch:42};}const body=JSON.parse(options.body);requests.push(body);if(requests.length===1)throw new TypeError('Failed to fetch');return restored(body);};
 await expect(client.restoreConversation('target',new AbortController().signal)).rejects.toThrow('Failed to fetch');expect(client.state.restore_candidate.id).toBe('target');
 await client.restoreConversation('target',new AbortController().signal);expect(reads).toBe(1);expect(requests[0]).toEqual(requests[1]);expect(requests[0]).not.toHaveProperty('id');expect(client.state.pending).toEqual([]);expect(client.state.next_seq).toBe(8);expect(client.state.cursor).toBe(55);expect(client.state.runs[0].text).toBe('answer');expect(client.state.history_before).toBe(4);
});
test('a definite concurrent takeover discards only the rejected restore candidate',async()=>{
 const client=fixture();client.accountHistoryRequest=async path=>{if(path.endsWith('/history'))return {connection_epoch:42};throw Object.assign(new Error('Conflict'),{status:409});};
 await expect(client.restoreConversation('target',new AbortController().signal)).rejects.toThrow('Conflict');expect(client.state.restore_candidate).toBeNull();expect(client.state.credentials.session_id).toBe('source');
});
test('viewing a remote history uses only reads and does not acquire a new capability',async()=>{
 const client=fixture(),calls=[];client.accountHistoryRequest=async(path,options={})=>{calls.push({path,method:options.method || 'GET'});return {runs:[{run_id:'old',status:'COMPLETED',input_text:'input',output_text:'answer',output_seq:1}],next_before:0};};
 await client.viewConversation('target',new AbortController().signal);expect(calls).toEqual([{path:'/target/history',method:'GET'}]);expect(client.state.history_read_only).toBe(true);expect(client.state.credentials.resume_token).toBe('');expect(client.state.runs[0].text).toBe('answer');
});
test('passive history refresh preserves pagination progress when the latest page overlaps',async()=>{
 const client=fixture();client.onState=()=>{};client.state={credentials:{session_id:'target'},pending:[],history_before:5,runs:[{id:'older',text:'old'},{id:'latest',text:'current'}],conversation:{server_run_count:10}};client.sessionEpoch=1;
 client.accountHistoryRequest=async()=>({runs:[{run_id:'latest',status:'COMPLETED',input_text:'input',output_text:'updated',output_seq:1}],next_before:9});
 await client.refreshReadOnlyHistory();expect(client.state.history_before).toBe(5);expect(client.state.runs[0].id).toBe('older');
});
test('adopting old read-only history rebuilds cursor/output alignment and preserves pending command identities',async()=>{
 const client=fixture();client.channelMode=true;client.channelId='web';client.channelDeviceId='desktop';client.onState=()=>{};
 client.state={credentials:{session_id:'target'},cursor:0,history_read_only:true,runs:[{id:'run',text:'saved answer',last_output_seq:7}],pending:[{command_id:'accepted',client_seq:1},{command_id:'never-sent',client_seq:2}],played:{run:7},audio_pending:[]};
 let reads=0;client.accountHistoryRequest=async()=>{reads++;return {server_seq:55};};
 await client.prepareChannel({expected_client_seq:2,accepted_command_ids:['accepted']},'target');
 expect(reads).toBe(1);expect(client.state.cursor).toBe(0);expect(client.state.runs[0].last_output_seq).toBe(0);expect(client.state.runs[0].text).toBe('saved answer');expect(client.state.channel_replay_until).toBe(55);expect(client.state.played).toEqual({});
 expect(client.state.pending).toEqual([{command_id:'never-sent',client_seq:2,delivery:'never_sent'}]);expect(client.state.channel_projection_version).toBe(1);
 await client.prepareChannel({expected_client_seq:2,accepted_command_ids:[]},'target');expect(reads).toBe(1);
 client.state.channel_replay_required=true;await client.prepareChannel({expected_client_seq:2,accepted_command_ids:[]},'target');expect(reads).toBe(2);
});
