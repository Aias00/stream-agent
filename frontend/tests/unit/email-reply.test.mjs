import test from 'node:test';
import assert from 'node:assert/strict';
import {parseEmailReply,isExecutionPreface,mailComposeLinks} from '../../src/email-reply.ts';
test('extracts a clean mail artifact from a concatenated public progress prefix',()=>{
 const value=parseEmailReply('正在获取完整索引。Subject: [VOTE] Contributor\n\nHi all,\n\n- One\n- Two\n\nThanks,\nProposer');
 assert.equal(value.preface,'正在获取完整索引。');assert.equal(value.subject,'[VOTE] Contributor');assert.match(value.body,/- One\n- Two/);assert(value.text.startsWith('Subject:'));assert(!value.text.includes('正在获取'));
});
test('supports standard fenced mail and CRLF without changing links or content',()=>{
 const body='Hi all,\n\n<script>untrusted</script>\nhttps://github.com/example/project/pull/1';
 const value=parseEmailReply('```text\r\nSubject: An email\r\n\r\n'+body.replaceAll('\n','\r\n')+'\r\n```');assert.equal(value.body,body);assert.equal(value.preface,'');
});
test('ordinary replies, inline mentions and unfinished email stay normal replies',()=>{
 for(const text of ['普通回答','Discuss the Subject: header\n\nThis is documentation.','Subject: missing body','Subject: test\n\n'])assert.equal(parseEmailReply(text),null);
});

test('only obvious tool progress moves to execution details and caveats remain in the answer',()=>{
 assert(isExecutionPreface('我先以原参数调用一次 `mcp_community_collect`，拿到 `generation_input` 与索引。'));
 assert(!isExecutionPreface('我先调用 mcp_community_collect，但采集失败，证据不完整。'));
 assert(!isExecutionPreface('Warning: generation_input is incomplete.'));
 assert(!isExecutionPreface('以下邮件仅覆盖指定日期范围内的贡献。'));
});

test('short mail links preserve subject, body, Unicode and reserved characters without header injection',()=>{
 const value=mailComposeLinks('主题 & test? #1','Hello + 你好\nLine 2 &bcc=evil@example.org');
 assert.equal(new URL(value.gmail).searchParams.get('su'),'主题 & test? #1');assert.equal(new URL(value.gmail).searchParams.get('body'),'Hello + 你好\nLine 2 &bcc=evil@example.org');assert.equal(new URL(value.gmail).searchParams.get('bcc'),null);
 const mail=new URL(value.mailto);assert.equal(mail.searchParams.get('body'),'Hello + 你好\r\nLine 2 &bcc=evil@example.org');
 assert(!new URL(mailComposeLinks('A\r\nB','x').mailto).searchParams.get('subject').includes('\n'));
});
test('local body stays complete while oversized Gmail GET is replaced by explicit paste fallback',()=>{
 const body='full body 你好 + & #\n'.repeat(1000);const value=mailComposeLinks('Complete list',body);
 assert(value.gmailNeedsPaste);assert.equal(value.gmail,null);assert.equal(new URL(value.mailto).searchParams.get('body'),body.replace(/\n/g,'\r\n'));
});
