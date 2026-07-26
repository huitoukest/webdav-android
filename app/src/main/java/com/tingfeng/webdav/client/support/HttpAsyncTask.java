package com.tingfeng.webdav.client.support;

import android.os.AsyncTask;

import java.util.concurrent.atomic.AtomicInteger;

@Deprecated
public class HttpAsyncTask extends AsyncTask {
    private Runnable runnable;
    private AtomicInteger runningSize;
    public HttpAsyncTask(Runnable runnable,AtomicInteger runningSize){
        this.runnable = runnable;
        this.runningSize = runningSize;
    }

    public Runnable getRunnable() {
        return runnable;
    }

    public void setRunnable(Runnable runnable) {
        this.runnable = runnable;
    }

    @Override
    protected Object doInBackground(Object[] objects) {
        try {
            this.getRunnable().run();
            return null;
        }finally {
            runningSize.addAndGet(-1);
        }
    }
}
