package it.comune.trieste.ouf.onboarding.application;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class ManagedFileProfileSerializationTest {
  private record Cell(String value) {}

  @Test void stopsJsonSerializationBeforeGrowingPastTheBudget() throws Exception {
    var completed=new AtomicBoolean();
    var json=new ObjectMapper().registerModule(new SimpleModule().addSerializer(Cell.class,new JsonSerializer<Cell>(){
      @Override public void serialize(Cell cell,JsonGenerator generator,SerializerProvider provider) throws IOException {
        generator.writeString(cell.value());
        completed.set(true);
      }
    }));
    var service=new ManagedFileService(null,json,null,null,null,null,null,null,null,null,null);
    var value=Map.of("cells",List.of(new Cell("\u20ac\n".repeat(12_000))));
    var exhausted=new IllegalArgumentException("gpkg.read-memory");

    assertSame(exhausted,assertThrows(IllegalArgumentException.class,()->service.writeBounded(value,bytes->{
      if(bytes>32L<<10) throw exhausted;
    })));
    assertFalse(completed.get());
    assertEquals(json.writeValueAsString(value),service.writeBounded(value,bytes->{}));
  }
}
