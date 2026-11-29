import 'dart:io';

import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:intl/intl.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:finance_ai_app/models/app_language.dart';
import 'package:finance_ai_app/repositories/app_repository.dart';
import 'package:finance_ai_app/screens/auth/login_page.dart';
import 'package:finance_ai_app/screens/main_scaffold.dart';
import 'package:finance_ai_app/services/remote_api_helper.dart';
import 'package:finance_ai_app/services/session_service.dart';
import 'package:finance_ai_app/widgets/common/primary_button.dart';

import '../../helpers/app_settings_scope.dart';
import '../../helpers/captured_logs.dart';
import '../../helpers/fake_backend.dart';
import '../../helpers/fake_local_store.dart';
import '../../helpers/fake_settings_repository.dart';

const String _loginPath = '/api/auth/login';
const String _failedTitle = 'Đăng nhập thất bại';

void main() {
  final backend = FakeBackend();

  setUpAll(() {
    RemoteApiHelper.instance.init(httpClientAdapter: backend);
    // A successful sign-in warms the home data up in the background; it must not reach a real database.
    AppRepository.instance.localStore = FakeLocalStore();
  });

  setUp(() async {
    SharedPreferences.setMockInitialValues({});
    await SessionService.clearSession();
    SharedPreferences.setMockInitialValues({});
    backend.reset();
    LoginScreen.home = (_) => const Scaffold(body: Text('home after sign-in'));
  });

  tearDown(() {
    LoginScreen.home = (_) => const MainScaffold();
    Intl.defaultLocale = null;
  });

  Future<void> signIn(
    WidgetTester tester, {
    bool untickRememberMe = false,
    AppLanguage language = AppLanguage.vietnamese,
  }) async {
    tester.view.physicalSize = const Size(800, 2000);
    tester.view.devicePixelRatio = 1.0;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      withAppSettings(
        const LoginScreen(),
        settings: FakeSettingsRepository(language: language),
      ),
    );
    await tester.pumpAndSettle();
    if (untickRememberMe) {
      await tester.tap(find.byType(Checkbox));
      await tester.pump();
    }

    await tester.enterText(find.byType(TextField).at(0), 'an@example.com');
    await tester.enterText(find.byType(TextField).at(1), 'Secret123');
    await tester.tap(
      find.descendant(
        of: find.byType(PrimaryButton),
        matching: find.byType(ElevatedButton),
      ),
    );
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pumpAndSettle();
  }

  for (final (failure, answer, expected) in [
    (
      'a 401',
      (RequestOptions _) => jsonResponse(401, {'code': 401}),
      'Sai email hoặc mật khẩu!',
    ),
    (
      'a 401 with the server message',
      (RequestOptions _) =>
          jsonResponse(401, {'code': 401, 'message': 'Tài khoản đã bị khóa'}),
      'Tài khoản đã bị khóa',
    ),
    (
      'a 403 for an account an administrator locked',
      (RequestOptions _) => jsonResponse(403, {
        'code': 'ACCOUNT_LOCKED',
        'message': 'Tài khoản đã bị khóa. Vui lòng liên hệ quản trị viên.',
      }),
      'Tài khoản đã bị khóa. Vui lòng liên hệ quản trị viên.',
    ),
    (
      'a 429 after too many wrong passwords',
      (RequestOptions _) => jsonResponse(429, {
        'message':
            'Tài khoản hoặc IP của bạn đang bị tạm khóa 15 phút do nhập sai quá 5 lần!',
      }),
      'Đăng nhập sai quá nhiều lần. Vui lòng thử lại sau 15 phút.',
    ),
    (
      'a server failure',
      (RequestOptions _) => jsonResponse(500, {
        'code': 500,
        'message': 'Hệ thống sự cố: java.lang.NullPointerException',
      }),
      'Máy chủ đang gặp sự cố. Vui lòng thử lại sau.',
    ),
    (
      'no connection',
      (RequestOptions _) =>
          throw const SocketException('Failed host lookup: api.ledgermind.dev'),
      'Không thể kết nối máy chủ. Vui lòng kiểm tra mạng và thử lại.',
    ),
  ]) {
    testWidgets(
      '$failure is told apart with a fixed text, never the raw error',
      (tester) async {
        backend.on('POST', _loginPath, answer);

        await withCapturedLogs((logs) async {
          await signIn(tester);
          expect(logs, isNotEmpty, reason: 'the raw error goes to the log');
        });

        expect(find.text(_failedTitle), findsOneWidget);
        expect(find.text(expected), findsOneWidget);
        expect(find.textContaining('Exception'), findsNothing);
        expect(find.textContaining('http'), findsNothing);
        expect(SessionService.currentToken, isNull);
      },
    );
  }

  testWidgets(
    'a 429 after too many wrong passwords is explained in English too',
    (tester) async {
      backend.on(
        'POST',
        _loginPath,
        (_) => jsonResponse(429, {
          'message':
              'Tài khoản hoặc IP của bạn đang bị tạm khóa 15 phút do nhập sai quá 5 lần!',
        }),
      );

      await withCapturedLogs((_) async {
        await signIn(tester, language: AppLanguage.english);
      });

      expect(
        find.text(
          'Too many failed sign-in attempts. Please try again in 15 minutes.',
        ),
        findsOneWidget,
      );
      expect(SessionService.currentToken, isNull);
    },
  );

  group('remember me', () {
    void answerTokensWithUser() => backend.on(
      'POST',
      _loginPath,
      (_) => okResponse({
        'token': 'access-1',
        'refreshToken': 'refresh-1',
        'user': {'id': 1},
      }),
    );

    testWidgets('is ticked by default and the session survives a cold start', (
      tester,
    ) async {
      answerTokensWithUser();
      await signIn(tester);

      // The sign-in left the login screen, so the box is gone: the session that survives proves it was ticked.
      expect(SessionService.currentToken, 'access-1');
      await SessionService.init();
      expect(SessionService.currentToken, 'access-1');
    });

    testWidgets('unticked, the session ends at the next cold start', (
      tester,
    ) async {
      answerTokensWithUser();
      await withCapturedLogs((_) async {
        await signIn(tester, untickRememberMe: true);

        expect(SessionService.currentToken, 'access-1');
        await SessionService.init();
      });
      expect(SessionService.currentToken, isNull);
      expect(SessionService.currentRefreshToken, isNull);
    });
  });
}
