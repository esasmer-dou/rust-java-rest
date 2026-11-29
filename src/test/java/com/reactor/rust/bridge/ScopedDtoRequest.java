package com.reactor.rust.bridge;

import com.dslplatform.json.CompiledJson;
import com.reactor.rust.annotations.NotBlank;
import com.reactor.rust.annotations.Request;

@CompiledJson
@Request
public record ScopedDtoRequest(@NotBlank String name) {
}
