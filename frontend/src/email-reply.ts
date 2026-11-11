/** Conservative compatibility for plain-text mail replies, independent of business type. */
export function parseEmailReply(value: string): {subject: string; body: string; preface: string; text: string} | null {
  let text=value.replace(/\r\n/g,"\n").trim();
  const fenced=/^```(?:text|plaintext|email)?\s*\n([\s\S]*?)\n```$/i.exec(text);
  if(fenced)text=fenced[1].trim();
  const header=/(?:^|\n|[。！？])(?:[ \t]*)(?:Subject|主题)[：:][ \t]*([^\n]+)\n[ \t]*\n/i.exec(text);
  if(!header)return null;
  const subject=header[1].trim(),body=text.slice(header.index+header[0].length).trim();
  if(!subject || !body)return null;
  const preface=text.slice(0,header.index+(/^[。！？]/.test(header[0]) ? 1 : 0)).trim();
  return {subject,body,preface,text:`Subject: ${subject}\n\n${body}`};
}

/** Only obvious tool-progress narration moves out of the answer; caveats stay visible. */
export function isExecutionPreface(text: string): boolean {
  return text.length<=1200 && /^(?:我先|我会|我将|正在|I['’]ll|I will|Let me|I need to)/i.test(text.trim())
    && /(?:\bmcp_[a-z0-9_]+\b|\bgeneration_input\b|\bsnapshot_id\b)/i.test(text)
    && !/(?:失败|错误|不足|不完整|未完成|无法|警告|未覆盖|尚未|\berror\b|\bfail(?:ed|ure)?\b|\bincomplete\b|\bcannot\b|\bwarning\b)/i.test(text);
}

/** Local mail retains full content; bound Gmail GET URLs after live 400 reproduction. */
export function mailComposeLinks(subject: string, body: string) {
  const title=subject.replace(/[\r\n]+/g," ");
  const mailtoBase=`mailto:?subject=${encodeURIComponent(title)}`;
  const gmailBase=`https://mail.google.com/mail/?view=cm&fs=1&su=${encodeURIComponent(title)}`;
  const normalized=body.replace(/\r?\n/g,"\r\n");
  const mailto=`${mailtoBase}&body=${encodeURIComponent(normalized)}`;
  const gmail=`${gmailBase}&body=${encodeURIComponent(body)}`;
  const gmailNeedsPaste=gmail.length>7000;
  return {mailto,gmail:gmailNeedsPaste?null:gmail,gmailNeedsPaste};
}
