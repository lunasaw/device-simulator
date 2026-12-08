package io.github.lunasaw.devicesimulator.core;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class WindowCheck {
  public static void main(String[] ignored) throws Exception {
    AtomicInteger sends=new AtomicInteger();
    var oneSlow=new CompletableFuture<Boolean>();
    var e=new ProtocolEngine() {
      public CompletableFuture<Boolean> start(String id) {
        return sends.incrementAndGet()==1 ? oneSlow : CompletableFuture.completedFuture(true);
      }
      public CompletableFuture<Boolean> tick(String id) { return CompletableFuture.completedFuture(true); }
      public CompletableFuture<Boolean> stop(String id) { return CompletableFuture.completedFuture(true); }
      public void close() {}
    };
    try(var c=new Coordinator(1000,e,null)) {
      if(!c.initialize(400,0,1000,1))throw new AssertionError("init");
      while(!c.snapshot().state().equals("READY"))Thread.sleep(10);
      if(!c.start())throw new AssertionError("start");
      Thread.sleep(550);
      int actual=sends.get();
      oneSlow.complete(true);
      if(actual<350)throw new AssertionError("one response starves the other dispatch slots: "+actual);
      c.stop();
    }
    System.out.println("PASS one stalled transaction does not exhaust a bounded dispatch window");
  }
}
