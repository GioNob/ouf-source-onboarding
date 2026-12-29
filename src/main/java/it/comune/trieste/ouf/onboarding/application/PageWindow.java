package it.comune.trieste.ouf.onboarding.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/** Cut only after access checks. The extra item proves continuation and is never part of a count. */
public record PageWindow<T>(List<T> items,boolean more) {
  public static <T> PageWindow<T> of(List<T> visible,int limit) {
    if(limit<1) throw new IllegalArgumentException();
    return new PageWindow<>(visible.subList(0,Math.min(limit,visible.size())),visible.size()>limit);
  }

  /** Resume each bounded query at the last candidate, even when the entire batch was denied.
   * Only the requested visible rows (including any lookahead) survive the next seek. */
  public static <K,T> List<T> visible(K after,int batchSize,int wanted,Function<K,List<T>> read,
      Function<T,K> key,Predicate<T> allowed) {
    if(batchSize<1 || wanted<1) throw new IllegalArgumentException();
    var visible=new ArrayList<T>();
    while(true) {
      var batch=read.apply(after);
      for(var row:batch) {
        if(allowed.test(row)) visible.add(row);
        if(visible.size()==wanted) return visible;
      }
      if(batch.size()<batchSize) return visible;
      var next=Objects.requireNonNull(key.apply(batch.getLast()));
      if(next.equals(after)) throw new IllegalStateException("Non-advancing page");
      after=next;
    }
  }

  public String countLabel() {
    return (more?"almeno ":"")+items.size();
  }
}
