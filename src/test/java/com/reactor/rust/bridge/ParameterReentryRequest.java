package com.reactor.rust.bridge;

import com.dslplatform.json.CompiledJson;

@CompiledJson
public record ParameterReentryRequest(String name) {}
