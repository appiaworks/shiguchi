package dev.appiaworks.shiguchi.sample.enrich.lambda;

import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;

/**
 * The Spring configuration the function boots. Nothing of its own: autoconfiguration brings the
 * gateway's routes, channels, the {@code Enricher} and {@code DataLoaderCaches}, driven by
 * {@code application.yml}. No component scan, so nothing in this package becomes a bean by accident.
 */
@SpringBootConfiguration
@EnableAutoConfiguration
public class EnrichmentApplication {}
