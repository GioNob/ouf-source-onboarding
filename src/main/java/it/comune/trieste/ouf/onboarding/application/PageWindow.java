package it.comune.trieste.ouf.onboarding.application;

import java.util.List;

/** Cut only after access checks. The extra item proves continuation and is never part of a count. */
public record PageWindow<T>(List<T> items,boolean more) {
  public static <T> PageWindow<T> of(List<T> visible,int limit) {
    if(limit<1) throw new IllegalArgumentException();
    return new PageWindow<>(visible.subList(0,Math.min(limit,visible.size())),visible.size()>limit);
  }

  public String countLabel() {
    return (more?"almeno ":"")+items.size();
  }
}
