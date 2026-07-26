package com.tingfeng.webdav.client.support;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

@Deprecated
public class AsyncTaskExecutor implements Executor {

    private AtomicInteger currentSize = new AtomicInteger(0);
    private int size;
    public AsyncTaskExecutor(int size){
        this.size = size;
    }

    @Override
    public void execute(Runnable command) {
        if(currentSize.addAndGet(1) <= size){
            new HttpAsyncTask(command, currentSize).execute();
        }else {
            currentSize.addAndGet(-1);
        }
    }

}
