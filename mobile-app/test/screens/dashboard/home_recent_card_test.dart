import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:intl/date_symbol_data_local.dart';

import 'package:finance_ai_app/models/transaction_model.dart';
import 'package:finance_ai_app/screens/dashboard/widgets/home_recent_card.dart';

import '../../helpers/app_settings_scope.dart';

TransactionModel _tx(String title, {String? id}) => TransactionModel(
  id: id,
  title: title,
  amount: 50000,
  date: DateTime(2026, 11, 20),
  category: 'Ăn uống',
  isExpense: true,
);

void main() {
  setUpAll(() => initializeDateFormatting('vi_VN'));

  Future<void> pumpCard(
    WidgetTester tester, {
    required List<TransactionModel> transactions,
    ValueChanged<int>? onServer,
    ValueChanged<TransactionModel>? onLocal,
  }) async {
    tester.view.physicalSize = const Size(600, 3000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      withAppSettings(
        Scaffold(
          body: SingleChildScrollView(
            child: HomeRecentCard(
              transactions: transactions,
              onOpenTransaction: onServer,
              onOpenLocalTransaction: onLocal,
              onAddTransaction: () {},
            ),
          ),
        ),
      ),
    );
    await tester.pump();
  }

  testWidgets('tapping a row without a server id opens it as a local one', (
    tester,
  ) async {
    final waiting = _tx('Chờ gửi');
    final opened = <TransactionModel>[];
    final serverIds = <int>[];
    await pumpCard(
      tester,
      transactions: [waiting],
      onServer: serverIds.add,
      onLocal: opened.add,
    );

    await tester.tap(find.text('Chờ gửi'));

    expect(opened, [waiting]);
    expect(serverIds, isEmpty);
  });

  testWidgets('tapping a row with a server id still opens it by id', (
    tester,
  ) async {
    final opened = <TransactionModel>[];
    final serverIds = <int>[];
    await pumpCard(
      tester,
      transactions: [_tx('Đã lưu', id: '42')],
      onServer: serverIds.add,
      onLocal: opened.add,
    );

    await tester.tap(find.text('Đã lưu'));

    expect(serverIds, [42]);
    expect(opened, isEmpty);
  });
}
