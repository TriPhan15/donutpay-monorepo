import 'dart:async';

import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:finance_ai_app/core/constants/transaction_categories.dart';
import 'package:finance_ai_app/core/theme/app_theme.dart';
import 'package:finance_ai_app/l10n/app_localizations.dart';
import 'package:finance_ai_app/main.dart';
import 'package:finance_ai_app/models/app_language.dart';
import 'package:finance_ai_app/screens/auth/login_page.dart';
import 'package:finance_ai_app/services/remote_api_helper.dart';
import 'package:finance_ai_app/services/session_service.dart';

import '../helpers/fake_backend.dart';
import '../helpers/fake_settings_repository.dart';
import '../helpers/recording_outbox.dart';

const String _refreshCall = 'POST /api/auth/refresh';
const String _homeText = 'Trang chủ';
// English on purpose: the text has to follow the language setting, not be written into the interceptor.
const String _accountLockedText =
    'Your account has been locked. Please contact the administrator.';
const String _sessionEndedText =
    'Your session has ended, for example because your password was changed. Please sign in again.';

ResponseBody _unauthorized() => jsonResponse(401, {
  'code': 401,
  'message': 'Phiên đăng nhập đã hết hiệu lực. Vui lòng đăng nhập lại.',
});

ResponseBody _accountLocked() =>
    jsonResponse(403, {'code': 403, 'message': 'Tài khoản đã bị khóa.'});

/// Counts the routes pushed on the app's navigator.
class _PushCounter extends NavigatorObserver {
  int pushes = 0;

  @override
  void didPush(Route<dynamic> route, Route<dynamic>? previousRoute) {
    pushes++;
  }
}

void main() {
  final backend = FakeBackend();
  late RecordingOutbox outbox;

  setUpAll(() {
    RemoteApiHelper.instance.init(
      httpClientAdapter: backend,
      settingsRepository: FakeSettingsRepository(language: AppLanguage.english),
    );
  });

  setUp(() async {
    SharedPreferences.setMockInitialValues({});
    backend.reset();
    outbox = RecordingOutbox();
    SessionService.outbox = () => outbox;
    await SessionService.clearSession();
    outbox.cleaned.clear();
    await SessionService.setCurrentUserId(1);
    await SessionService.setTokens('access-token', 'refresh-token');
    // getInstance() hands out one shared Future: made again here, so the clean-up inside the test gets one of its own zone.
    SharedPreferences.setMockInitialValues({});
    backend.on('POST', '/api/auth/refresh', (_) => _unauthorized());
  });

  /// A signed-in app with the global keys of DonutPayApp, which is all the interceptor can reach: no BuildContext.
  Future<_PushCounter> pumpSignedInApp(WidgetTester tester) async {
    final observer = _PushCounter();
    await tester.pumpWidget(
      MaterialApp(
        navigatorKey: navigatorKey,
        navigatorObservers: [observer],
        theme: AppTheme.lightTheme,
        locale: AppLanguage.english.locale,
        localizationsDelegates: AppLocalizations.localizationsDelegates,
        supportedLocales: AppLocalizations.supportedLocales,
        home: const Scaffold(body: Text(_homeText)),
      ),
    );
    // The home route itself.
    observer.pushes = 0;
    return observer;
  }

  /// Starts [request] and records how it ends, without waiting: fake time only moves when the test pumps.
  void record(Future<Object?> request, List<Object?> outcomes) {
    request.then<void>(
      (_) => outcomes.add(null),
      onError: (Object error) => outcomes.add(error),
    );
  }

  Future<void> letTheRequestsRun(WidgetTester tester) async {
    // Dio moves every request along with zero-length timers, which only fire when the fake clock moves.
    for (var i = 0; i < 10; i++) {
      await tester.pump(const Duration(milliseconds: 100));
    }
    await tester.pumpAndSettle();
  }

  Matcher isDioError(int status) => isA<DioException>().having(
    (e) => e.response?.statusCode,
    'status code',
    status,
  );

  testWidgets(
    'requests refused together while the session cannot be renewed: one refresh, one redirect to the login screen, one toast',
    (tester) async {
      final pushes = await pumpSignedInApp(tester);
      backend.on('GET', '/api/budgets', (_) => _unauthorized());
      backend.on(
        'GET',
        '/api/notifications/unread-count',
        (_) => _unauthorized(),
      );

      final outcomes = <Object?>[];
      record(RemoteApiHelper.instance.getBudgets(), outcomes);
      record(RemoteApiHelper.instance.getUnreadNotificationCount(), outcomes);
      record(RemoteApiHelper.instance.getBudgets(), outcomes);
      await letTheRequestsRun(tester);

      // Each waiting request ends with its own 401 instead of hanging.
      expect(outcomes, hasLength(3));
      expect(outcomes, everyElement(isDioError(401)));
      expect(backend.calls.where((c) => c == _refreshCall), hasLength(1));
      expect(pushes.pushes, 1);
      expect(find.byType(LoginScreen), findsOneWidget);
      expect(find.text(_homeText), findsNothing);
      expect(find.text(_sessionEndedText), findsOneWidget);
      expect(SessionService.currentToken, isNull);
      expect(SessionService.currentRefreshToken, isNull);
      expect(SessionService.currentUserId, isNull);

      // Let the toast time out, so nothing is left running.
      await tester.pump(const Duration(seconds: 5));
      await tester.pumpAndSettle();
      expect(find.text(_sessionEndedText), findsNothing);
    },
  );

  testWidgets(
    'a session that cannot be renewed empties the cached categories of the user it belonged to',
    (tester) async {
      await pumpSignedInApp(tester);
      TransactionCategories.expenseSelectable = ['Nuôi mèo'];
      TransactionCategories.incomeSelectable = ['Lương'];
      backend.on('GET', '/api/budgets', (_) => _unauthorized());

      final outcomes = <Object?>[];
      record(RemoteApiHelper.instance.getBudgets(), outcomes);
      await letTheRequestsRun(tester);

      expect(find.byType(LoginScreen), findsOneWidget);
      expect(TransactionCategories.forType(isExpense: true), isEmpty);
      expect(TransactionCategories.forType(isExpense: false), isEmpty);

      await tester.pump(const Duration(seconds: 5));
      await tester.pumpAndSettle();
    },
  );

  testWidgets(
    'a session that cannot be renewed cleans the synced outbox rows of the user it belonged to',
    (tester) async {
      await pumpSignedInApp(tester);
      backend.on('GET', '/api/budgets', (_) => _unauthorized());

      final outcomes = <Object?>[];
      record(RemoteApiHelper.instance.getBudgets(), outcomes);
      await letTheRequestsRun(tester);

      expect(outbox.cleaned, [1]);

      await tester.pump(const Duration(seconds: 5));
      await tester.pumpAndSettle();
    },
  );

  test('the session-ended text exists in Vietnamese and in English', () {
    final vietnamese = lookupAppLocalizations(
      AppLanguage.vietnamese.locale,
    ).sessionEnded;
    final english = lookupAppLocalizations(
      AppLanguage.english.locale,
    ).sessionEnded;

    expect(english, _sessionEndedText);
    expect(vietnamese, isNotEmpty);
    expect(vietnamese, isNot(english));
  });

  testWidgets(
    'a 401 that arrives after the session has ended neither refreshes nor redirects again',
    (tester) async {
      final pushes = await pumpSignedInApp(tester);
      final lateAnswer = Completer<ResponseBody>();
      backend.on(
        'GET',
        '/api/notifications/unread-count',
        (_) => lateAnswer.future,
      );
      backend.on('GET', '/api/budgets', (_) => _unauthorized());

      final outcomes = <Object?>[];
      // Leaves with the session's token; its answer comes only after the session has been ended.
      record(RemoteApiHelper.instance.getUnreadNotificationCount(), outcomes);
      record(RemoteApiHelper.instance.getBudgets(), outcomes);
      await letTheRequestsRun(tester);
      expect(pushes.pushes, 1);
      expect(outcomes, hasLength(1));

      lateAnswer.complete(_unauthorized());
      await letTheRequestsRun(tester);

      expect(outcomes, hasLength(2));
      expect(outcomes, everyElement(isDioError(401)));
      expect(backend.calls.where((c) => c == _refreshCall), hasLength(1));
      expect(pushes.pushes, 1);
      expect(find.text(_sessionEndedText), findsOneWidget);

      await tester.pump(const Duration(seconds: 5));
      await tester.pumpAndSettle();
    },
  );

  testWidgets(
    'requests refused because the account is locked: no refresh, one redirect to the login screen, the locked toast',
    (tester) async {
      final pushes = await pumpSignedInApp(tester);
      backend.on('GET', '/api/budgets', (_) => _accountLocked());
      backend.on(
        'GET',
        '/api/notifications/unread-count',
        (_) => _accountLocked(),
      );

      final outcomes = <Object?>[];
      record(RemoteApiHelper.instance.getBudgets(), outcomes);
      record(RemoteApiHelper.instance.getUnreadNotificationCount(), outcomes);
      await letTheRequestsRun(tester);

      expect(outcomes, hasLength(2));
      expect(outcomes, everyElement(isDioError(403)));
      expect(backend.calls.where((c) => c == _refreshCall), isEmpty);
      expect(pushes.pushes, 1);
      expect(find.byType(LoginScreen), findsOneWidget);
      expect(find.text(_accountLockedText), findsOneWidget);
      expect(find.text(_sessionEndedText), findsNothing);
      expect(SessionService.currentToken, isNull);
      expect(SessionService.currentUserId, isNull);

      await tester.pump(const Duration(seconds: 5));
      await tester.pumpAndSettle();
    },
  );

  testWidgets('a 403 for another reason keeps the session', (tester) async {
    final pushes = await pumpSignedInApp(tester);
    backend.on(
      'GET',
      '/api/budgets',
      (_) => jsonResponse(403, {'code': 403, 'message': 'Không có quyền'}),
    );

    final outcomes = <Object?>[];
    record(RemoteApiHelper.instance.getBudgets(), outcomes);
    await letTheRequestsRun(tester);

    expect(outcomes, [isDioError(403)]);
    expect(pushes.pushes, 0);
    expect(find.text(_homeText), findsOneWidget);
    expect(SessionService.currentToken, 'access-token');
  });
}
