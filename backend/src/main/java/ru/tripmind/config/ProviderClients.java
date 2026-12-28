package ru.tripmind.config;

import ru.tripmind.integration.http.ProviderHttp;

/** Бин существует только при явном включении live-режима, адаптеры обращаются к нему позже. */
public record ProviderClients(ProviderHttp searchApi, ProviderHttp frankfurter) {}
