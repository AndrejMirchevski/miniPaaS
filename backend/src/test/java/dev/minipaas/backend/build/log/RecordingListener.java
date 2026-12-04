package dev.minipaas.backend.build.log;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

class RecordingListener implements BuildLogListener {

    final List<String> lines = new CopyOnWriteArrayList<>();
    final CountDownLatch closed = new CountDownLatch(1);

    @Override
    public void onLine(String line) {
        lines.add(line);
    }

    @Override
    public void onClose() {
        closed.countDown();
    }

    boolean isClosed() {
        return closed.getCount() == 0;
    }
}
