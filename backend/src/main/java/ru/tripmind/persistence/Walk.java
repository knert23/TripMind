package ru.tripmind.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.UUID;

/** Временный маршрут варианта; при отказе поставщика могут остаться только остановки. */
@Entity
@Table(name = "walks")
public class Walk {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "option_id", nullable = false, unique = true)
    private SearchOption option;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "stops", nullable = false, columnDefinition = "jsonb")
    private String stops;

    @Column(name = "distance_meters")
    private Double distanceMeters;

    @Column(name = "walking_seconds")
    private Double walkingSeconds;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "geometry", columnDefinition = "jsonb")
    private String geometry;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "weather", nullable = false, columnDefinition = "jsonb")
    private String weather;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "warnings", nullable = false, columnDefinition = "jsonb")
    private String warnings;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "legs", nullable = false, columnDefinition = "jsonb")
    private String legs;

    protected Walk() {
    }

    public Walk(SearchOption option, String stops, Double distanceMeters, Double walkingSeconds, String
                geometry, String weather, String warnings) {
        this(option, stops, distanceMeters, walkingSeconds, geometry, weather, warnings, "[]");
    }

    public Walk(SearchOption option, String stops, Double distanceMeters, Double walkingSeconds, String geometry,
                String weather, String warnings, String legs) {
        this.option = option;
        this.stops = stops;
        this.distanceMeters = distanceMeters;
        this.walkingSeconds = walkingSeconds;
        this.geometry = geometry;
        this.weather = weather;
        this.warnings = warnings;
        this.legs = legs;
    }

    public UUID getId() {
        return id;
    }

    public SearchOption getOption() {
        return option;
    }

    public String getStops() {
        return stops;
    }

    public Double getDistanceMeters() {
        return distanceMeters;
    }

    public Double getWalkingSeconds() {
        return walkingSeconds;
    }

    public String getGeometry() {
        return geometry;
    }

    public String getWeather() {
        return weather;
    }

    public String getWarnings() {
        return warnings;
    }
}
