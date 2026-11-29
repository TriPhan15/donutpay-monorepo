/// How far ahead a transaction may be dated: core-backend refuses a transaction dated more than [maxAhead] after now
/// (400 "Ngày giao dịch không được ở tương lai."), so the forms stop the user before sending it.
class TransactionDateLimit {
  TransactionDateLimit._();

  static const Duration maxAhead = Duration(days: 1);

  /// The `message` core-backend refuses such a transaction with.
  static const String serverRefusal = 'Ngày giao dịch không được ở tương lai.';

  /// The latest moment a transaction may have at [now].
  static DateTime latest(DateTime now) => now.add(maxAhead);

  /// Whether [moment] is later than [latest] at [now] (the current time when left out).
  static bool isTooFarAhead(DateTime moment, {DateTime? now}) =>
      moment.isAfter(latest(now ?? DateTime.now()));
}
