package org.freecash.swaphall;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.freecash.swaphall.Model.*;

/** Replays an append-only capture from its configured start. Empty updates still prove the saved tip. */
public record FileSource(Path path, Head origin) implements Source {
    @Override public Window read(Head after, Set<String> addresses) throws IOException {
        Window all = JSON.fromJson(Files.readString(path),Window.class);
        all.verify(origin);
        int offset = Math.toIntExact(after.height() - origin.height());
        require(offset >= 0 && offset <= all.frames().size(), "Capture behind saved height");
        Head saved = offset == 0 ? origin : all.frames().get(offset-1).block();
        if (!saved.equals(after)) throw new Fork();
        return new Window(saved,all.tip(),all.frames().subList(offset,all.frames().size()));
    }
}
