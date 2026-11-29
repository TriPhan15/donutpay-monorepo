import 'package:flutter_test/flutter_test.dart';

import 'package:finance_ai_app/core/utils/transaction_date_limit.dart';

void main() {
  final now = DateTime(2026, 11, 29, 10, 0);

  test('the latest moment is one day after now', () {
    expect(TransactionDateLimit.latest(now), DateTime(2026, 11, 30, 10, 0));
  });

  test('exactly one day ahead is allowed', () {
    expect(
      TransactionDateLimit.isTooFarAhead(
        DateTime(2026, 11, 30, 10, 0),
        now: now,
      ),
      isFalse,
    );
  });

  test('a minute past one day ahead is too far', () {
    expect(
      TransactionDateLimit.isTooFarAhead(
        DateTime(2026, 11, 30, 10, 1),
        now: now,
      ),
      isTrue,
    );
  });

  test('a past moment is never too far ahead', () {
    expect(
      TransactionDateLimit.isTooFarAhead(DateTime(2025, 1, 1), now: now),
      isFalse,
    );
  });
}
