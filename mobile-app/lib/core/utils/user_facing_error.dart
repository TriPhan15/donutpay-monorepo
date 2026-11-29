import 'dart:io';

import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';

import 'package:finance_ai_app/l10n/app_localizations.dart';
import 'package:finance_ai_app/models/app_language.dart';

/// What the user is told, and what the log keeps, when a request fails. The screen only ever shows a fixed text or a
/// message core-backend wrote for a 4xx: never the exception, its stack trace or the request URL.
class UserFacingError {
  UserFacingError._();

  /// The language core-backend writes `message` in. It ignores Accept-Language, so in any other language the app shows
  /// its own text instead.
  static const AppLanguage serverLanguage = AppLanguage.vietnamese;

  /// The `code` core-backend gives a login refused because an administrator locked the account.
  static const String accountLockedCode = 'ACCOUNT_LOCKED';

  /// How core-backend's `message` starts when it refuses a locked account: the API answers a request of an account that
  /// was locked after signing in with 403 and this message, its `code` being only the status.
  static const String accountLockedServerMessage = 'Tài khoản đã bị khóa';

  static const Set<DioExceptionType> _timeouts = {
    DioExceptionType.connectionTimeout,
    DioExceptionType.sendTimeout,
    DioExceptionType.receiveTimeout,
  };

  /// No answer = [AppLocalizations.errorTimeout] or [AppLocalizations.errorNetwork]; 5xx =
  /// [AppLocalizations.errorServer] (core-backend puts raw exceptions there); 401 = the server's message or
  /// [unauthorizedMessage]; other 4xx = the server's message or [rejectedMessage]. The server's message is used only
  /// while [loc] is in [serverLanguage]. Anything that is not a [DioException] gets [fallback]. Unset texts default to
  /// [AppLocalizations.errorSessionExpired] and [AppLocalizations.errorUnexpected]. A locked account ([isAccountLocked])
  /// is always [AppLocalizations.accountLocked].
  static String messageOf(
    Object error,
    AppLocalizations loc, {
    String? unauthorizedMessage,
    String? rejectedMessage,
    String? fallback,
  }) {
    if (error is! DioException) return fallback ?? loc.errorUnexpected;
    final status = error.response?.statusCode;
    if (status == null) {
      return _timeouts.contains(error.type)
          ? loc.errorTimeout
          : loc.errorNetwork;
    }
    if (status >= HttpStatus.internalServerError) return loc.errorServer;
    if (isAccountLocked(error)) return loc.accountLocked;
    final serverMessage = readsServerMessages(loc)
        ? serverMessageOf(error.response?.data)
        : null;
    if (status == HttpStatus.unauthorized) {
      return serverMessage ?? unauthorizedMessage ?? loc.errorSessionExpired;
    }
    return serverMessage ?? rejectedMessage ?? loc.errorUnexpected;
  }

  /// Whether [error] is core-backend's 403 for an account an administrator locked: the `code` of a login answer, or the
  /// message of any other request.
  static bool isAccountLocked(Object error) {
    if (error is! DioException) return false;
    final response = error.response;
    if (response?.statusCode != HttpStatus.forbidden) return false;
    final body = response?.data;
    if (body is! Map) return false;
    if (body['code'] == accountLockedCode) return true;
    return serverMessageOf(body)?.startsWith(accountLockedServerMessage) ??
        false;
  }

  /// Whether core-backend refused [error]'s request with 429: on a sign-in, too many wrong passwords from this email or
  /// this IP (LoginAttemptService).
  static bool isTooManyRequests(Object error) =>
      error is DioException &&
      error.response?.statusCode == HttpStatus.tooManyRequests;

  /// Whether a user reading [loc] can read the messages core-backend writes (see [serverLanguage]).
  static bool readsServerMessages(AppLocalizations loc) =>
      loc.localeName.startsWith(serverLanguage.languageCode);

  /// The non-blank `message` of a core-backend answer [body], trimmed, or null when there is none. It is in
  /// [serverLanguage]: check [readsServerMessages] before showing it.
  static String? serverMessageOf(Object? body) {
    final message = body is Map ? body['message'] : null;
    if (message is! String) return null;
    final trimmed = message.trim();
    return trimmed.isEmpty ? null : trimmed;
  }

  /// Logs that [operation] failed with the status or the kind of error only; the raw text stays out of the UI.
  static void log(String operation, Object error) {
    final reason = error is DioException
        ? '${error.response?.statusCode ?? error.type.name}'
        : '${error.runtimeType}';
    debugPrint('$operation failed ($reason): $error');
  }
}
