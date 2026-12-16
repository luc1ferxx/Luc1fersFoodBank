package io.github.luc1ferxx.foodbank.service;


import io.github.luc1ferxx.foodbank.exception.HotItemBusyException;
import io.github.luc1ferxx.foodbank.repository.MenuItemRepository.LimitedStock;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;


import java.util.List;


class HotItemAdmissionTests {

    private static final LimitedStock FIRST = new LimitedStock(1, 20);
    private static final LimitedStock SECOND = new LimitedStock(2, 20);


    @Test
    void disabledOrIrrelevantItemsDoNotEvenNeedSynchronization() {
        new HotItemAdmission("", 1).enter(List.of(FIRST));
        HotItemAdmission cap = new HotItemAdmission("1", 1);
        cap.enter(List.of());
        cap.enter(List.of(SECOND));
    }


    @Test
    void failingRegistrationReturnsEverySlot() {
        HotItemAdmission cap = new HotItemAdmission("1,2", 1);
        for (int i = 0; i < 2; i++) {
            Assertions.assertThrows(IllegalStateException.class, () -> cap.enter(List.of(FIRST, SECOND)));
        }
    }


    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1,1", "1,", ",2", "a"})
    void malformedConfigurationFailsAtStartup(String ids) {
        Assertions.assertThrows(IllegalArgumentException.class, () -> new HotItemAdmission(ids, 1));
    }


    @Test
    void zeroSlotsCannotDisableAProductByMistake() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> new HotItemAdmission("1", 0));
    }


    @Test
    void fullSecondItemReleasesTheFirstImmediatelyAndAnAbortedTransactionReturnsItsSlots() {
        HotItemAdmission cap = new HotItemAdmission("1, 2", 2);
        TransactionSynchronizationManager.initSynchronization();
        try {
            cap.enter(List.of(SECOND));
            cap.enter(List.of(SECOND));
            Assertions.assertThrows(HotItemBusyException.class, () -> cap.enter(List.of(FIRST, SECOND)));
            cap.enter(List.of(FIRST));
            cap.enter(List.of(FIRST));
            Assertions.assertThrows(HotItemBusyException.class, () -> cap.enter(List.of(FIRST)));
            for (var hook : TransactionSynchronizationManager.getSynchronizations()) {
                hook.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
            cap.enter(List.of(FIRST, SECOND));
            cap.enter(List.of(FIRST, SECOND));
            Assertions.assertThrows(HotItemBusyException.class, () -> cap.enter(List.of(FIRST)));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
