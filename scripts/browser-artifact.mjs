import { copyFile, mkdtemp, readFile, rm, stat, chmod } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';

// A running Spring Boot process loads nested JARs lazily. Repackaging its file in place
// can corrupt later class/resource reads, even if the process started successfully.
export default async function prepareBrowserArtifact() {
  const source=resolve(process.env.AGENT_TEST_JAR||'target/stream-agent-0.1.0-SNAPSHOT.jar');
  let before;
  try{before=await stat(source);}catch(error){if(error.code==='ENOENT'&&!process.env.AGENT_TEST_JAR)return;throw error;}
  const directory=await mkdtemp(join(tmpdir(),'stream-agent-browser-artifact-'));
  try {
    const artifact=join(directory,'stream-agent.jar');await copyFile(source,artifact);const after=await stat(source);
    if(before.size!==after.size||before.mtimeMs!==after.mtimeMs)throw new Error('JAR changed during browser artifact snapshot; finish packaging before starting tests');
    await chmod(artifact,0o400);process.env.AGENT_TEST_JAR=artifact;
    console.log('Browser server JAR SHA-256: '+createHash('sha256').update(await readFile(artifact)).digest('hex'));
    return async()=>{await rm(directory,{recursive:true,force:true});};
  }catch(error){await rm(directory,{recursive:true,force:true});throw error;}
}
