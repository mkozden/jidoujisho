import 'dart:async';

import 'package:flutter/material.dart';
import 'package:media_kit/media_kit.dart';
import 'package:media_kit_video/media_kit_video.dart';

/// The state of a [JidoujishoPlayerController] at one moment.
@immutable
class JidoujishoPlayerValue {
  /// Create a player state.
  const JidoujishoPlayerValue({
    this.isInitialized = false,
    this.position = Duration.zero,
    this.duration = Duration.zero,
    this.isPlaying = false,
    this.isEnded = false,
    this.isBuffering = false,
    this.aspectRatio = 16 / 9,
  });

  /// Whether the media has loaded and its tracks and length are known.
  final bool isInitialized;

  /// Current playback position.
  final Duration position;

  /// Length of the media, or zero if unknown.
  final Duration duration;

  /// Whether the player is playing rather than paused.
  final bool isPlaying;

  /// Whether playback has reached the end of the media.
  final bool isEnded;

  /// Whether the player is waiting for data before it can continue.
  final bool isBuffering;

  /// Width divided by height of the video.
  final double aspectRatio;

  /// Copy this state with some values changed.
  JidoujishoPlayerValue copyWith({
    bool? isInitialized,
    Duration? position,
    Duration? duration,
    bool? isPlaying,
    bool? isEnded,
    bool? isBuffering,
    double? aspectRatio,
  }) {
    return JidoujishoPlayerValue(
      isInitialized: isInitialized ?? this.isInitialized,
      position: position ?? this.position,
      duration: duration ?? this.duration,
      isPlaying: isPlaying ?? this.isPlaying,
      isEnded: isEnded ?? this.isEnded,
      isBuffering: isBuffering ?? this.isBuffering,
      aspectRatio: aspectRatio ?? this.aspectRatio,
    );
  }
}

/// Plays media with mpv through media_kit.
///
/// This keeps the method names the player pages used with VLC, so that the
/// pages do not depend on which backend plays the media.
class JidoujishoPlayerController extends ValueNotifier<JidoujishoPlayerValue> {
  JidoujishoPlayerController._({
    required this.dataSource,
    required this.isFile,
    required this.player,
    required this.videoController,
  }) : super(const JidoujishoPlayerValue());

  /// Create a player, set it up and start playing [dataSource].
  ///
  /// [start] is where playback begins. [audioLanguages] are preferred audio
  /// track languages, in order. [externalAudioUrl] is played alongside a
  /// stream that has no audio of its own. [cacheSeconds] is how far ahead
  /// the player reads.
  static Future<JidoujishoPlayerController> open({
    required String dataSource,
    required bool isFile,
    required bool hardwareAcceleration,
    required bool useOpenSLES,
    Duration start = Duration.zero,
    List<String> audioLanguages = const [],
    String? externalAudioUrl,
    int cacheSeconds = 10,
  }) async {
    Player player = Player(
      configuration: const PlayerConfiguration(logLevel: MPVLogLevel.warn),
    );
    VideoController videoController = VideoController(
      player,
      configuration: VideoControllerConfiguration(
        enableHardwareAcceleration: hardwareAcceleration,
      ),
    );

    JidoujishoPlayerController controller = JidoujishoPlayerController._(
      dataSource: dataSource,
      isFile: isFile,
      player: player,
      videoController: videoController,
    );

    NativePlayer? native =
        player.platform is NativePlayer ? player.platform as NativePlayer : null;
    if (native != null) {
      // The app finds, extracts and draws subtitles itself. mpv must not
      // look for subtitle files or select a subtitle track.
      await native.setProperty('sub-auto', 'no');
      await native.setProperty('sid', 'no');
      await native.setProperty('cache-secs', '$cacheSeconds');
      await native.setProperty('demuxer-readahead-secs', '$cacheSeconds');
      // mpv tries these in order, so the second one is a fallback.
      await native.setProperty(
          'ao', useOpenSLES ? 'opensles,audiotrack' : 'audiotrack,opensles');
      if (audioLanguages.isNotEmpty) {
        await native.setProperty('alang', audioLanguages.join(','));
      }
    }

    controller._listen();

    await player.open(
      Media(dataSource, start: start == Duration.zero ? null : start),
    );

    if (externalAudioUrl != null && externalAudioUrl != dataSource) {
      await player.setAudioTrack(AudioTrack.uri(externalAudioUrl));
    }

    return controller;
  }

  /// The file path or URL being played.
  final String dataSource;

  /// Whether [dataSource] is a local file.
  final bool isFile;

  /// The mpv player.
  final Player player;

  /// Draws the video of [player].
  final VideoController videoController;

  final List<StreamSubscription<dynamic>> _subscriptions = [];
  final List<VoidCallback> _onInitListeners = [];
  bool _disposed = false;

  /// How often position changes are passed on. mpv reports the position
  /// every frame, but the pages only need a few updates a second.
  static const Duration _positionInterval = Duration(milliseconds: 200);
  DateTime _lastPositionUpdate = DateTime.fromMillisecondsSinceEpoch(0);

  void _listen() {
    PlayerStream stream = player.stream;
    _subscriptions.addAll([
      stream.position.listen((position) {
        DateTime now = DateTime.now();
        _lastPositionEvent = now;
        if (now.difference(_lastPositionUpdate) < _positionInterval) {
          return;
        }
        _lastPositionUpdate = now;
        _update(value.copyWith(position: position));
      }),
      stream.duration.listen((duration) {
        _update(value.copyWith(duration: duration));
        _checkInitialized();
      }),
      stream.playing.listen((playing) {
        _update(value.copyWith(isPlaying: playing));
      }),
      stream.completed.listen((completed) {
        _update(value.copyWith(
          isEnded: completed,
          position: completed ? player.state.position : null,
        ));
      }),
      stream.buffering.listen((buffering) {
        _update(value.copyWith(isBuffering: buffering));
      }),
      stream.width.listen((_) => _updateAspectRatio()),
      stream.height.listen((_) => _updateAspectRatio()),
      stream.tracks.listen((_) => _checkInitialized()),
      stream.error.listen((error) {
        debugPrint('mpv: $error');
        _addLog('error: $error');
      }),
      stream.log.listen((log) {
        _addLog('${log.level} ${log.prefix}: ${log.text.trim()}');
      }),
    ]);
  }

  /// Diagnostics for tracking down playback problems, shown in dev builds.
  DateTime? _lastPositionEvent;
  DateTime? _lastSeekSent;
  DateTime? _lastSeekReturned;
  Duration? _lastSeekTarget;
  final List<String> _recentLogs = [];

  void _addLog(String line) {
    _recentLogs.add('${_clock(DateTime.now())} $line');
    if (_recentLogs.length > 6) {
      _recentLogs.removeAt(0);
    }
  }

  static String _clock(DateTime? time) {
    if (time == null) {
      return '-';
    }
    String two(int n) => n.toString().padLeft(2, '0');
    return '${two(time.hour)}:${two(time.minute)}:${two(time.second)}';
  }

  /// A few lines describing what mpv is doing, for dev builds.
  Future<String> debugSummary() async {
    if (_disposed) {
      return '';
    }
    List<String> lines = [];
    if (player.platform is NativePlayer) {
      NativePlayer native = player.platform as NativePlayer;
      Future<String> get(String name) async {
        try {
          return await native
              .getProperty(name)
              .timeout(const Duration(milliseconds: 500));
        } catch (e) {
          return e is TimeoutException ? 'TIMEOUT' : '?';
        }
      }

      lines.add('mpv pos ${await get('time-pos')} '
          'pause ${await get('pause')} '
          'seeking ${await get('seeking')} '
          'idle ${await get('core-idle')}');
      lines.add('cache-wait ${await get('paused-for-cache')} '
          'hwdec ${await get('hwdec-current')} '
          'eof ${await get('eof-reached')}');
    }
    lines.add('app pos ${value.position.inSeconds}s '
        'playing ${value.isPlaying} buffering ${value.isBuffering}');
    lines.add('last pos event ${_clock(_lastPositionEvent)}  '
        'now ${_clock(DateTime.now())}');
    lines.add('seek to ${_lastSeekTarget?.inSeconds ?? '-'}s '
        'sent ${_clock(_lastSeekSent)} '
        'returned ${_clock(_lastSeekReturned)}');
    lines.addAll(_recentLogs);
    return lines.join('\n');
  }

  void _update(JidoujishoPlayerValue newValue) {
    if (_disposed) {
      return;
    }
    value = newValue;
  }

  void _updateAspectRatio() {
    int? width = player.state.width;
    int? height = player.state.height;
    if (width == null || height == null || width == 0 || height == 0) {
      return;
    }
    _update(value.copyWith(aspectRatio: width / height));
  }

  /// The media counts as loaded once its length or any of its audio or
  /// video tracks are known. Live streams have no length.
  void _checkInitialized() {
    if (value.isInitialized || _disposed) {
      return;
    }
    Tracks tracks = player.state.tracks;
    bool hasTracks = tracks.audio.any((track) => _isRealTrack(track.id)) ||
        tracks.video.any((track) => _isRealTrack(track.id));
    if (player.state.duration == Duration.zero && !hasTracks) {
      return;
    }

    _update(value.copyWith(
      isInitialized: true,
      duration: player.state.duration,
    ));
    List<VoidCallback> listeners = List.of(_onInitListeners);
    _onInitListeners.clear();
    for (VoidCallback listener in listeners) {
      listener();
    }
  }

  static bool _isRealTrack(String id) => id != 'auto' && id != 'no';

  /// Run [listener] once the media has loaded, or soon if it already has.
  void addOnInitListener(VoidCallback listener) {
    if (value.isInitialized) {
      scheduleMicrotask(listener);
    } else {
      _onInitListeners.add(listener);
    }
  }

  /// Kept for the pages written for VLC, which loaded media lazily. The
  /// media is opened as soon as the controller is created.
  Future<void> initialize() async {}

  /// Start or resume playback.
  Future<void> play() async {
    if (_disposed) {
      return;
    }
    await player.play();
  }

  /// Pause playback.
  Future<void> pause() async {
    if (_disposed) {
      return;
    }
    await player.pause();
  }

  /// Pause playback ahead of closing or reopening the media. The media
  /// itself is released by [dispose].
  Future<void> stop() async {
    await pause();
  }

  /// Go to [position].
  Future<void> seekTo(Duration position) async {
    if (_disposed) {
      return;
    }
    if (position < Duration.zero) {
      position = Duration.zero;
    }
    _update(value.copyWith(position: position, isEnded: false));

    // media_kit 1.1.11 runs Player.seek in a newly spawned isolate and
    // holds the player's lock until it returns. After the app has been in
    // the background for a while that isolate can stop returning, which
    // breaks seeking, and every call queued behind it such as pause, until
    // the app restarts. Setting time-pos seeks on the calling isolate, the
    // same way play and pause already work.
    _lastSeekTarget = position;
    _lastSeekSent = DateTime.now();
    _lastSeekReturned = null;
    if (player.platform is NativePlayer) {
      await (player.platform as NativePlayer).setProperty(
        'time-pos',
        (position.inMilliseconds / 1000).toStringAsFixed(3),
      );
    } else {
      await player.seek(position);
    }
    _lastSeekReturned = DateTime.now();
  }

  /// Go to [milliseconds] from the start.
  Future<void> setTime(int milliseconds) async {
    await seekTo(Duration(milliseconds: milliseconds));
  }

  /// Play again from the start after the media has ended.
  Future<void> replay() async {
    await seekTo(Duration.zero);
    await play();
  }

  /// The audio tracks in the media, by mpv track ID, in stream order.
  Future<Map<int, String>> getAudioTracks() async {
    return _trackLabels(player.state.tracks.audio
        .map((track) => (track.id, track.title, track.language)));
  }

  /// How many audio tracks the media has.
  Future<int> getAudioTracksCount() async {
    return (await getAudioTracks()).length;
  }

  /// The mpv track ID of the audio track being played.
  Future<int?> getAudioTrack() async {
    if (player.platform is NativePlayer) {
      String id = await (player.platform as NativePlayer)
          .getProperty('current-tracks/audio/id');
      int? parsed = int.tryParse(id);
      if (parsed != null) {
        return parsed;
      }
    }
    return int.tryParse(player.state.track.audio.id);
  }

  /// Play the audio track with the mpv track ID [id].
  Future<void> setAudioTrack(int id) async {
    AudioTrack track = player.state.tracks.audio
        .firstWhere((track) => track.id == '$id', orElse: AudioTrack.auto);
    await player.setAudioTrack(track);
  }

  /// The subtitle tracks in the media, by mpv track ID, in stream order.
  Future<Map<int, String>> getSpuTracks() async {
    return _trackLabels(player.state.tracks.subtitle
        .map((track) => (track.id, track.title, track.language)));
  }

  Map<int, String> _trackLabels(
      Iterable<(String id, String? title, String? language)> tracks) {
    Map<int, String> labels = {};
    for (final (id, title, language) in tracks) {
      int? number = int.tryParse(id);
      if (number == null) {
        continue;
      }
      List<String> parts = [
        if (title != null && title.isNotEmpty) title,
        if (language != null && language.isNotEmpty) '[$language]',
      ];
      labels[number] = parts.isEmpty ? 'Track $number' : parts.join(' - ');
    }
    return Map.fromEntries(
        labels.entries.toList()..sort((a, b) => a.key.compareTo(b.key)));
  }

  @override
  Future<void> dispose() async {
    if (_disposed) {
      return;
    }
    _disposed = true;
    _onInitListeners.clear();
    for (StreamSubscription<dynamic> subscription in _subscriptions) {
      await subscription.cancel();
    }
    super.dispose();
    await player.dispose();
  }
}
