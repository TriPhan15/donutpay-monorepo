package vn.edu.huit.finance.core.Util;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DateBoundsTest {

    @Test
    void theTextShownToUsersIsTheEarliestDate() {
        assertEquals(DateBounds.EARLIEST_DATE,
                LocalDate.parse(DateBounds.EARLIEST_DATE_TEXT, DateTimeFormatter.ofPattern("dd/MM/yyyy")));
    }

    @Test
    void theEarliestDayItselfIsAllowed() {
        assertFalse(DateBounds.isBeforeEarliest(LocalDate.of(2000, 1, 1)));
    }

    @Test
    void theDayBeforeTheEarliestIsRefused() {
        assertTrue(DateBounds.isBeforeEarliest(LocalDate.of(1999, 12, 31)));
    }

    @Test
    void aMissingDateIsNotRefused() {
        assertFalse(DateBounds.isBeforeEarliest(null));
    }
}
