package org.streamagent.infrastructure.resources;

import org.springframework.stereotype.Component;
import org.streamagent.domain.resources.VersionedResourceProvider;

import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Reads shared local Git objects, never a checkout, network transport, hook or external diff. */
@Component
public final class GitResourceProvider implements VersionedResourceProvider {
    private final Semaphore processes = new Semaphore(4);

    /** Fixed metadata only. Never carries stderr, commands, paths or resource content. */
    public static final class ReadFailure extends IllegalArgumentException {
        public final boolean overBudget;
        public final long observedBytesAtLeast;
        public final int byteLimit, exitCode;
        public ReadFailure(boolean overBudget, long observedBytesAtLeast, int byteLimit, int exitCode) {
            super(overBudget ? "resource output exceeds byte budget" : "resource command exited unsuccessfully");
            this.overBudget=overBudget;this.observedBytesAtLeast=observedBytesAtLeast;
            this.byteLimit=byteLimit;this.exitCode=exitCode;
        }
    }


    private static final class BoundedDiffInput extends FilterInputStream {
        private long seen;
        BoundedDiffInput(InputStream in){super(in);}
        private void account(int n){if(n>0 && (seen+=n)>64L*1024*1024)throw new ReadFailure(true,seen,64*1024*1024,-1);}
        @Override public int read()throws IOException {int n=in.read();account(n<0?0:1);return n;}
        @Override public int read(byte[] b,int off,int len)throws IOException {int n=in.read(b,off,len);account(n);return n;}
    }

    private record Output(byte[] bytes, boolean truncated, int exit) {}

    public String kind() {
        return "git";
    }

    private static void version(String version) {
        if (version == null || !version.matches("[a-f0-9]{40}|[a-f0-9]{64}"))
            throw new IllegalArgumentException("full immutable resource version required");
    }

    public static void path(String path) {
        if (path == null
                || path.isBlank()
                || path.length() > 512
                || path.startsWith("/")
                || path.contains("\\")
                || path.indexOf(':') >= 0
                || path.codePoints().anyMatch(Character::isISOControl)
                || Arrays.stream(path.split("/", -1))
                        .anyMatch(
                                p ->
                                        p.isEmpty()
                                                || p.equals(".")
                                                || p.equals("..")
                                                || p.equalsIgnoreCase(".git")))
            throw new IllegalArgumentException("invalid resource path");
    }

    private Output command(
            Path location, Runnable guard, int max, boolean partial, String... arguments) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        boolean acquired = false;
        Process process = null;
        try {
            while (!(acquired = processes.tryAcquire(20, TimeUnit.MILLISECONDS))) {
                guard.run();
                if (System.nanoTime() >= until)
                    throw new IllegalStateException("resource reader busy");
            }
            guard.run();
            if (!Files.isDirectory(location)
                    || !Files.isRegularFile(location.resolve("HEAD"))
                    || !Files.isDirectory(location.resolve("objects")))
                throw new IllegalArgumentException("resource cache unavailable");
            var command =
                    new ArrayList<>(
                            List.of(
                                    "/usr/bin/git",
                                    "--no-replace-objects",
                                    "--git-dir=" + location.toRealPath(),
                                    "-c",
                                    "core.hooksPath=/dev/null",
                                    "-c",
                                    "grep.recurseSubmodules=false",
                                    "-c",
                                    "submodule.recurse=false"));
            command.addAll(List.of(arguments));
            var builder =
                    new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
            var env = builder.environment();
            env.clear();
            env.put("PATH", "/usr/bin:/bin");
            env.put("LC_ALL", "C");
            env.put("GIT_CONFIG_NOSYSTEM", "1");
            env.put("GIT_CONFIG_GLOBAL", "/dev/null");
            env.put("GIT_NO_LAZY_FETCH", "1");
            env.put("GIT_TERMINAL_PROMPT", "0");
            process = builder.start();
            process.getOutputStream().close();
            var running = process;
            var bytes = new CompletableFuture<Output>();
            Thread.ofVirtual()
                    .start(
                            () -> {
                                try (var input = running.getInputStream();
                                        var output = new ByteArrayOutputStream()) {
                                    byte[] buffer = new byte[4096];
                                    int count;
                                    boolean truncated = false;
                                    while ((count = input.read(buffer)) != -1) {
                                        int remaining = max - output.size();
                                        output.write(buffer, 0, Math.min(remaining, count));
                                        if (count > remaining) {
                                            truncated = true;
                                            running.destroyForcibly();
                                            break;
                                        }
                                    }
                                    bytes.complete(new Output(output.toByteArray(), truncated, 0));
                                } catch (Exception error) {
                                    bytes.completeExceptionally(error);
                                }
                            });
            while (!running.waitFor(20, TimeUnit.MILLISECONDS)) {
                guard.run();
                if (System.nanoTime() >= until)
                    throw new IllegalStateException("resource read timed out");
            }
            guard.run();
            var result = bytes.get(Math.max(1, until - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (result.truncated() && !partial)
                throw new ReadFailure(true, (long) max + 1, max, running.exitValue());
            if (!result.truncated() && running.exitValue() != 0
                    && !(partial && running.exitValue() == 1))
                throw new ReadFailure(false, result.bytes().length, max, running.exitValue());
            return new Output(result.bytes(), result.truncated(), running.exitValue());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("resource read interrupted");
        } catch (IOException | ExecutionException | TimeoutException failure) {
            throw new IllegalStateException("resource read unavailable");
        } finally {
            if (process != null) {
                process.destroyForcibly();
                try {
                    process.getInputStream().close();
                } catch (IOException ignored) {
                }
            }
            if (acquired) processes.release();
        }
    }

    private static String text(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("resource is not UTF-8 text");
        }
    }

    public void validateVersion(Path location, String revision, Runnable guard) {
        version(revision);
        if (!text(command(location, guard, 100, false, "cat-file", "-t", revision).bytes())
                .strip()
                .equals("commit"))
            throw new IllegalArgumentException("resource version is not a commit");
    }

    public List<Entry> entries(Path location, String revision, Runnable guard) {
        version(revision);
        byte[] bytes =
                command(
                                location,
                                guard,
                                2 * 1024 * 1024,
                                false,
                                "ls-tree",
                                "-r",
                                "-z",
                                "-l",
                                "--full-tree",
                                revision)
                        .bytes();
        var result = new ArrayList<Entry>();
        for (String row : text(bytes).split("\u0000")) {
            if (row.isEmpty()) continue;
            int tab = row.indexOf('\t');
            if (tab < 0) throw new IllegalStateException("invalid resource tree");
            var fields = row.substring(0, tab).strip().split("\\s+");
            if (fields.length != 4) throw new IllegalStateException("invalid resource entry");
            if (!fields[0].equals("100644") && !fields[0].equals("100755")) continue;
            String name = row.substring(tab + 1);
            try {
                path(name);
            } catch (IllegalArgumentException unsupported) {
                continue;
            }
            result.add(new Entry(name, fields[2], Long.parseLong(fields[3])));
            if (result.size() > 20000)
                throw new IllegalArgumentException("resource tree budget exceeded");
        }
        return List.copyOf(result);
    }

    public String read(Path location, String revision, String name, Runnable guard) {
        path(name);
        var entry =
                entries(location, revision, guard).stream()
                        .filter(e -> e.path().equals(name))
                        .findFirst()
                        .orElseThrow(
                                () -> new IllegalArgumentException("resource file unavailable"));
        if (entry.bytes() > 65536)
            throw new IllegalArgumentException("resource file exceeds 64KiB");
        String value =
                text(
                        command(location, guard, 65536, false, "cat-file", "blob", entry.objectId())
                                .bytes());
        if (value.codePoints()
                .anyMatch(c -> Character.isISOControl(c) && c != 10 && c != 13 && c != 9))
            throw new IllegalArgumentException("binary resource file");
        return value;
    }

    public String diff(Path location, String base, String head, String name, Runnable guard) {
        version(base);
        version(head);
        if (name == null) throw new IllegalArgumentException("resource path required");
        if (!name.isEmpty()) path(name);
        var args =
                new ArrayList<>(
                        List.of(
                                "diff",
                                "--no-ext-diff",
                                "--no-textconv",
                                "--no-color",
                                "--no-renames",
                                "--unified=3",
                                base,
                                head,
                                "--"));
        if (!name.isEmpty()) args.add(":(literal)" + name);
        return text(
                command(location, guard, 4 * 1024 * 1024, false, args.toArray(String[]::new))
                        .bytes());
    }

    /** Streams the immutable diff through a bounded decoder; never materializes an unbounded diff. */
    public DiffPage diffPage(Path location,String base,String head,String name,int offset,int count,Runnable guard) {
        version(base);version(head);
        if(name==null || offset<0 || count<0 || count>7000)throw new IllegalArgumentException("invalid diff cursor");
        if(!name.isEmpty())path(name);
        if(!processes.tryAcquire())throw new IllegalStateException("resource reader busy");
        Process process=null;
        try {
            var args=new ArrayList<>(List.of("/usr/bin/git","--no-replace-objects","--git-dir="+location.toRealPath(),
                "-c","core.hooksPath=/dev/null","-c","submodule.recurse=false","diff","--no-ext-diff","--no-textconv","--no-color","--no-renames","--unified=3",base,head,"--"));
            if(!name.isEmpty())args.add(":(literal)"+name);
            var builder=new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
            var env=builder.environment();env.clear();env.put("PATH","/usr/bin:/bin");env.put("LC_ALL","C");env.put("GIT_CONFIG_NOSYSTEM","1");env.put("GIT_CONFIG_GLOBAL","/dev/null");env.put("GIT_NO_LAZY_FETCH","1");env.put("GIT_TERMINAL_PROMPT","0");
            guard.run();process=builder.start();process.getOutputStream().close();var child=process;
            var future=new CompletableFuture<DiffPage>();
            Thread.ofVirtual().start(()->{
                try {
                    var digest=java.security.MessageDigest.getInstance("SHA-256");
                    var input=new java.security.DigestInputStream(new BoundedDiffInput(child.getInputStream()),digest);
                    var decoder=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
                    var page=new StringBuilder();var full=new StringBuilder();int total=0;
                    // UTF-16 cursor convention matches the existing coverage ledger and tool protocol.
                    try(var reader=new InputStreamReader(input,decoder)) {
                        char[] chunk=new char[4096];int n;
                        while((n=reader.read(chunk))!=-1) {
                            guard.run();
                            if((long)total+n>64L*1024*1024)throw new ReadFailure(true,(long)total+n,64*1024*1024,-1);
                            for(int i=0;i<n;i++) {
                                char c=chunk[i];int at=total+i;
                                if(at==offset && Character.isLowSurrogate(c))throw new IllegalArgumentException("invalid diff cursor");
                                if(at>=offset && at<offset+count)page.append(c);
                            }
                            if(full!=null){if(total+n<=4*1024*1024)full.append(chunk,0,n);else full=null;}
                            total+=n;
                        }
                    }
                    if(offset>total)throw new IllegalArgumentException("invalid diff cursor");
                    if(!page.isEmpty() && Character.isHighSurrogate(page.charAt(page.length()-1)))page.setLength(page.length()-1);
                    future.complete(new DiffPage(page.toString(),java.util.HexFormat.of().formatHex(digest.digest()),total,offset+page.length(),full==null?null:full.toString()));
                } catch(Exception failure){future.completeExceptionally(failure);}
            });
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(20);
            while(!process.waitFor(20,TimeUnit.MILLISECONDS)){guard.run();if(System.nanoTime()>=deadline)throw new IllegalStateException("resource read timed out");}
            var result=future.get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
            if(process.exitValue()!=0)throw new ReadFailure(false,0,0,process.exitValue());
            guard.run();return result;
        } catch(InterruptedException e){Thread.currentThread().interrupt();throw new java.util.concurrent.CancellationException("resource read interrupted");}
        catch(ExecutionException e){if(e.getCause() instanceof RuntimeException r)throw r;throw new IllegalArgumentException("resource is not UTF-8 text");}
        catch(IOException|TimeoutException e){throw new IllegalStateException("resource read unavailable");}
        finally {if(process!=null && process.isAlive()){process.destroyForcibly();try{process.waitFor(3,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}}processes.release();}
    }

    public Search search(Path location, String revision, String query, Runnable guard) {
        version(revision);
        if (query == null
                || query.isBlank()
                || query.length() > 200
                || query.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("invalid resource query");
        var output =
                command(
                        location,
                        guard,
                        8000,
                        true,
                        "grep",
                        "--no-textconv",
                        "-I",
                        "-n",
                        "-F",
                        "-m",
                        "2",
                        "-e",
                        query,
                        revision,
                        "--");
        // Search may be clipped inside a UTF-8 character; replacement is explicit preview data.
        return new Search(new String(output.bytes(), StandardCharsets.UTF_8), output.truncated());
    }
}
