package dev.questrewind.core;

import java.util.*;
import java.util.concurrent.*;

/** Runs device work one job at a time and keeps a readable log of each. */
public class Jobs {
    public interface Work { void run(Job j) throws Exception; }

    public static final class Job implements DeviceBackend.Log {
        final String id = UUID.randomUUID().toString().substring(0, 8);
        final String title;
        final long created = System.currentTimeMillis();
        private String status = "queued", error = "";
        private final List<Object> log = new ArrayList<>();

        Job(String t) { title = t; }
        public synchronized void line(String s) { log.add(Util.redact(s)); if (log.size() > 300) log.remove(0); }
        synchronized void state(String s, String e) { status = s; error = e; }
        public synchronized Map<String, Object> view() { return Json.map("id", id, "title", title, "created", created, "status", status, "error", error, "log", new ArrayList<>(log)); }
    }

    private final LinkedList<Job> jobs = new LinkedList<>();
    private final ExecutorService runner = Executors.newSingleThreadExecutor(Downloader.daemon("device"));

    public Map<String, Object> start(String title, final Work w) {
        final Job j = new Job(title);
        synchronized (jobs) { jobs.addFirst(j); while (jobs.size() > 40) jobs.removeLast(); }
        runner.submit(new Runnable() {
            public void run() {
                j.state("running", "");
                try { w.run(j); j.state("done", ""); }
                catch (Exception e) { j.line("Stopped: " + Util.message(e)); j.state("failed", Util.message(e)); }
            }
        });
        return j.view();
    }

    public List<Object> list() {
        List<Object> l = new ArrayList<>();
        synchronized (jobs) { for (Job j : jobs) l.add(j.view()); }
        return l;
    }
}
