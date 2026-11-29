package dev.appiaworks.shiguchi.sample.enrich.flink;

import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;

/**
 * The headless gateway the enrich operator starts: auto-configuration only, no component scan and
 * no web server ({@code spring.main.web-application-type=none} in {@code application.yml}). What it
 * contributes is the {@link dev.appiaworks.shiguchi.graphql.Enricher} bean and the services it
 * loads.
 */
@SpringBootConfiguration
@EnableAutoConfiguration
public class EnrichmentApplication {}
