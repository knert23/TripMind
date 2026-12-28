package ru.tripmind.planning.port;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Currency;
import java.util.List;

/** Порт возвращает только согласованные пары, не промежуточные сегменты из выдачи. */
@FunctionalInterface
public interface FlightPort {
    List<Offer> find(Query query);

    default Coverage findWithCoverage(Query query) {
        return new Coverage(find(query), false);
    }

    /** Переоценка с доказательством выбранного вылета; обычный адаптер не может подменить её общим поиском. */
    default Coverage findWithPinnedOutbound(Query query, List<SegmentKey> outbound) {
        return new Coverage(List.of(), true);
    }

    // Часть проверенных пар сохранена, даже если другой запрос возврата завершился сбоем.
    record Coverage(List<Offer> offers, boolean incomplete) {
        public Coverage { offers = List.copyOf(offers); }
    }


    record Query(List<String> originAirports, List<String> destinationAirports,
                 LocalDate outboundDate, LocalDate returnDate, int adults, Currency currency) {
        public Query {
            originAirports = List.copyOf(originAirports);
            destinationAirports = List.copyOf(destinationAirports);
        }
    }

    record Segment(String number, String carrier, String departureAirport, String arrivalAirport,
                   LocalDateTime departureLocal, ZoneId departureZone,
                   LocalDateTime arrivalLocal, ZoneId arrivalZone) {}

    /** Только устойчивые публичные поля сегмента; не содержит токен поставщика. */
    record SegmentKey(String number, String from, String to, LocalDateTime departure, ZoneId departureZone,
                      LocalDateTime arrival, ZoneId arrivalZone) {
        public static List<SegmentKey> keys(List<Segment> segments) {
            return segments.stream().map(s -> new SegmentKey(s.number(), s.departureAirport(), s.arrivalAirport(),
                    s.departureLocal(), s.departureZone(), s.arrivalLocal(), s.arrivalZone())).toList();
        }
    }

    enum ReturnAssociation { NOT_OBSERVED, TOKEN_SENT_ECHO_MATCHED, TOKEN_SENT_ECHO_MISSING }

    // Полная цена за всех путешественников; null означает, что итог не подтверждён.
    record Offer(String source, String sourceId, List<Segment> outbound, List<Segment> inbound,
                 ProviderPrice groupTotal, ReturnAssociation returnAssociation) {
        public Offer(String source, String sourceId, List<Segment> outbound, List<Segment> inbound,
                     ProviderPrice groupTotal) {
            this(source, sourceId, outbound, inbound, groupTotal, ReturnAssociation.NOT_OBSERVED);
        }

        public Offer {
            outbound = List.copyOf(outbound);
            inbound = List.copyOf(inbound);
        }
    }
}
