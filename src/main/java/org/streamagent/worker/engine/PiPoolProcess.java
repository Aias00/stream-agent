package org.streamagent.worker.engine;

import java.io.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** A distinct remote-process stream handle. EOF is never a process-tree cleanup proof. */
public final class PiPoolProcess extends Process {
    private final SocketChannel channel;
    private final CountDownLatch ended=new CountDownLatch(1);
    private final AtomicBoolean closed=new AtomicBoolean();
    private final InputStream input;
    private final OutputStream output;
    public PiPoolProcess(Path path,byte[] request)throws IOException {
        channel=SocketChannel.open(StandardProtocolFamily.UNIX);
        try{channel.connect(UnixDomainSocketAddress.of(path));write(request);}catch(IOException e){channel.close();throw e;}
        input=new InputStream(){
            public int read()throws IOException{byte[] b=new byte[1];return read(b,0,1)<0?-1:Byte.toUnsignedInt(b[0]);}
            public int read(byte[] b,int off,int len)throws IOException{int n=channel.read(ByteBuffer.wrap(b,off,len));if(n<0)finish();return n;}
            public void close(){destroy();}
        };
        output=new OutputStream(){
            public void write(int v)throws IOException{write(new byte[]{(byte)v},0,1);}
            public void write(byte[] b,int off,int len)throws IOException{var buf=ByteBuffer.wrap(b,off,len);while(buf.hasRemaining())channel.write(buf);}
            public void close()throws IOException{channel.shutdownOutput();}
        };
    }
    private void write(byte[] b)throws IOException{var buffer=ByteBuffer.wrap(b);while(buffer.hasRemaining())channel.write(buffer);}
    private void finish(){ended.countDown();}
    public OutputStream getOutputStream(){return output;}
    public InputStream getInputStream(){return input;}
    public InputStream getErrorStream(){return InputStream.nullInputStream();} // supervisor drains stderr independently
    public int waitFor()throws InterruptedException{ended.await();return 0;}
    public boolean waitFor(long n,TimeUnit unit)throws InterruptedException{return ended.await(n,unit);}
    public int exitValue(){if(isAlive())throw new IllegalThreadStateException();return 0;}
    public boolean isAlive(){return ended.getCount()!=0;}
    public void destroy(){if(closed.compareAndSet(false,true)){try{channel.close();}catch(IOException ignored){}finish();}}
    public Process destroyForcibly(){destroy();return this;}
}
