(function () {
  if (window.__yspFullscreen) return;
  if (!document.head) return;
  window.__yspFullscreen = true;

  // 样式让 video 固定铺满整个视口，页面其他内容全部压到下面
  var style = document.createElement('style');
  style.innerHTML =
    'html,body{overflow:hidden!important;background:#000!important;}' +
    'video{position:fixed!important;top:0!important;left:0!important;' +
    'width:100vw!important;height:100vh!important;object-fit:contain!important;' +
    'z-index:2147483640!important;background:#000!important;}';
  document.head.appendChild(style);

  // 全屏冻结层：换台或降档时把当前画面截成一张图盖住网页，
  // 等新流真正出画再撤掉，避免看到网页自己的海报或加载动画。
  var freeze = document.createElement('div');
  freeze.id = '__ysp_freeze';
  freeze.style.cssText =
    'position:fixed;top:0;left:0;right:0;bottom:0;z-index:2147483647;' +
    'background:#000;display:none;';
  var freezeImg = document.createElement('img');
  freezeImg.style.cssText = 'width:100%;height:100%;object-fit:contain;display:block;';
  freeze.appendChild(freezeImg);
  (document.body || document.documentElement).appendChild(freeze);

  var switchGen = 0;
  // 由原生层注入：默认画质档位（hd / shd / fhd）
  var YSP_DEFN = '__YSP_DEFN__';

  function hideFreeze() {
    freeze.style.display = 'none';
    freezeImg.removeAttribute('src');
  }

  // 等新流真正出画的那一帧再揭开冻结层：优先用 requestVideoFrameCallback
  // （首帧呈现即回调），不支持时退化为短延时。
  function revealOnFrame(gen, v) {
    var done = false;
    function reveal() {
      if (done) return;
      done = true;
      if (gen === switchGen) hideFreeze();
    }
    if (v && typeof v.requestVideoFrameCallback === 'function') {
      try {
        v.requestVideoFrameCallback(reveal);
        setTimeout(reveal, 240);
        return;
      } catch (e) {}
    }
    setTimeout(reveal, 80);
  }

  function capture(v) {
    try {
      if (!v || !v.videoWidth || !v.videoHeight) return false;
      var t0 = Date.now();
      // 冻结帧只是盖住换台等待，不需要原分辨率：限制到 1280 宽，
      // 老设备上 drawImage 的 GPU 回读和 toDataURL 都便宜很多。
      var scale = Math.min(1, 1280 / v.videoWidth);
      var c = document.createElement('canvas');
      c.width = Math.round(v.videoWidth * scale);
      c.height = Math.round(v.videoHeight * scale);
      c.getContext('2d').drawImage(v, 0, 0, c.width, c.height);
      freezeImg.src = c.toDataURL('image/jpeg', 0.82);
      console.log('capture ' + c.width + 'x' + c.height + ' +' + (Date.now() - t0) + 'ms');
      return true;
    } catch (e) {
      console.log('capture failed ' + e);
      return false;
    }
  }

  function findTva() {
    function walk(vm, depth) {
      if (!vm || depth > 15) return null;
      var o = vm.$options || {};
      if ((o.name || o._componentTag) === 'TVA') return vm;
      var children = vm.$children || [];
      for (var i = 0; i < children.length; i++) {
        var found = walk(children[i], depth + 1);
        if (found) return found;
      }
      return null;
    }
    var app = document.querySelector('#app');
    if (app && app.__vue__) {
      var found = walk(app.__vue__, 0);
      if (found) return found;
    }
    var nodes = document.querySelectorAll('.container');
    for (var i = 0; i < nodes.length; i++) {
      var vm = nodes[i].__vue__;
      while (vm) {
        var o = vm.$options || {};
        if ((o.name || o._componentTag) === 'TVA') return vm;
        vm = vm.$parent;
      }
    }
    return null;
  }

  function findLivePlayer() {
    var nodes = document.querySelectorAll('.container');
    for (var i = 0; i < nodes.length; i++) {
      var vm = nodes[i].__vue__;
      while (vm) {
        if (vm.$data && vm.$data.qualityList) {
          var p = vm.$parent;
          while (
            p &&
            !(p.$options && p.$options.methods && p.$options.methods.getLiveUrlsByVid)
          ) {
            p = p.$parent;
          }
          if (p) return p;
        }
        vm = vm.$parent;
      }
    }
    return null;
  }

  // 网页默认拉 fhd（1080P，单个分片 2.5MB），老设备上首片下载和软解都吃力。
  // 把播放器方法的默认档位改成目标档位（默认 shd 720P），换台更快，也符合目标设备。
  function patchQuality() {
    var vm = findLivePlayer();
    if (!vm) return null;
    if (vm.__yspQualityPatched) return vm;
    var orig = vm.getLiveUrlsByVid;
    if (typeof orig !== 'function') return null;
    vm.__yspQualityPatched = true;
    vm.__yspOrigGetUrls = orig;
    vm.getLiveUrlsByVid = function (pid, vid, defn, adjust) {
      var t0 = Date.now();
      console.log(
        'resolve start pid=' + pid + ' vid=' + vid + ' defn=' + (defn || YSP_DEFN) + ' t=' + t0
      );
      var p = orig.call(this, pid, vid, defn || YSP_DEFN, adjust === undefined ? 1 : adjust);
      if (p && typeof p.then === 'function') {
        p.then(
          function () {
            console.log('resolve done in ' + (Date.now() - t0) + 'ms');
          },
          function (e) {
            console.log('resolve failed in ' + (Date.now() - t0) + 'ms ' + e);
          }
        );
      }
      return p;
    };
    console.log('quality patch applied defn=' + YSP_DEFN);
    return vm;
  }

  window.__yspSwitch = function (pid) {
    var gen = ++switchGen;
    console.log('switch press pid=' + pid + ' t=' + Date.now());
    var v = document.querySelector('video');
    var beforeSrc = v ? String(v.currentSrc || v.src || '') : '';
    var beforeTime = v ? v.currentTime : 0;
    var captured = capture(v);
    freeze.style.display = 'block';
    if (!captured) console.log('switch capture unavailable, keep previous frame');

    var tva = findTva();
    if (!tva) {
      hideFreeze();
      return 'no-tva';
    }
    var playerVm = patchQuality();
    var list = [].concat(tva.tabA || [], tva.tabB || []);
    var target = null;
    for (var i = 0; i < list.length; i++) {
      if (String(list[i].pid) === String(pid)) {
        target = list[i];
        break;
      }
    }
    if (!target) {
      hideFreeze();
      return 'no-channel';
    }
    console.log('switch target pid=' + target.pid + ' streamId=' + target.streamId);

    // changeTV() 会做 router.replace + init()（节目单等请求），换台后要等
    // 300ms 左右才开始取流。播放器实际只依赖 TVA 的 videoConfig（pid/vid），
    // 直接替换这个对象能立即触发播放器的 watcher；失败再退回 changeTV。
    var direct = false;
    try {
      if (tva.videoConfig && target.streamId) {
        var cfg = {};
        for (var k in tva.videoConfig) cfg[k] = tva.videoConfig[k];
        cfg.pid = target.pid;
        cfg.vid = target.streamId;
        if (target.coverUrl) cfg.poster = target.coverUrl;
        tva.tvIndex = target;
        tva.videoConfig = cfg;
        direct = true;
        console.log('switch direct videoConfig t=' + Date.now());
      }
    } catch (e) {
      console.log('switch direct failed ' + e);
    }
    if (!direct) {
      try {
        tva.changeTV(target);
        console.log('switch changeTV returned t=' + Date.now());
      } catch (e) {
        hideFreeze();
        return 'err:' + e;
      }
    }

    var deadline = Date.now() + 8000;
    var retried = false;
    var lastWaitLog = 0;
    var timer = setInterval(function () {
      if (gen !== switchGen) {
        // 已经发起了更新的换台，交给新的监视器
        clearInterval(timer);
        return;
      }
      var nv = document.querySelector('video');
      if (Date.now() - lastWaitLog > 1000) {
        lastWaitLog = Date.now();
        console.log(
          'switch wait rs=' +
            (nv ? nv.readyState : -1) +
            ' paused=' +
            (nv ? nv.paused : '?') +
            ' t=' +
            (nv ? Number(nv.currentTime).toFixed(2) : '?') +
            ' src=' +
            (nv ? String(nv.currentSrc || nv.src).slice(-48) : 'none')
        );
      }
      if (nv && nv.readyState >= 2 && !nv.paused && nv.videoWidth > 0) {
        var src = String(nv.currentSrc || nv.src || '');
        var restarted = src !== beforeSrc || nv.currentTime < beforeTime - 0.5;
        if (restarted) {
          console.log(
            'switch ready ' +
              Date.now() +
              ' t=' +
              Number(nv.currentTime).toFixed(2) +
              ' ' +
              nv.videoWidth +
              'x' +
              nv.videoHeight
          );
          clearInterval(timer);
          revealOnFrame(gen, nv);
          return;
        }
      }
      if (Date.now() > deadline) {
        // 有些频道可能没有低档位，回落到网页默认的 fhd 再试一次
        var svid = target.streamId;
        if (!retried && svid && playerVm && playerVm.__yspOrigGetUrls) {
          retried = true;
          deadline = Date.now() + 8000;
          console.log('switch retry fhd pid=' + pid + ' streamId=' + svid);
          try {
            playerVm.__yspOrigGetUrls.call(playerVm, String(pid), String(svid), 'fhd', 1);
          } catch (e) {
            console.log('switch retry failed ' + e);
          }
          return;
        }
        clearInterval(timer);
        hideFreeze();
        try {
          YspHost.onSwitchFailed();
        } catch (e) {}
      }
    }, 60);
    return 'ok';
  };

  // 页面首次取流发生在注入之前，站点按默认 fhd 拉流。出画后如果分辨率
  // 高于目标档位，用站点的换档路径原地换到 shd（adjust=0），老设备解码轻一半。
  // 降档期间盖住画面（和换台同一套冻结层），新流就绪再揭开；shd 不可用就退回 fhd。
  function downgradeToShd(v) {
    if (window.__yspDowngraded || YSP_DEFN === 'fhd') return;
    if (!v || v.videoHeight <= 720) return;
    var vm = patchQuality();
    var cfg = vm && vm.videoConfig;
    if (!vm || !cfg || !cfg.pid || !cfg.vid) return;
    window.__yspDowngraded = true;
    var gen = ++switchGen;
    var captured = capture(v);
    freeze.style.display = 'block';
    if (!captured) console.log('downgrade capture unavailable');
    console.log(
      'initial downgrade to ' + YSP_DEFN + ' pid=' + cfg.pid + ' from=' + v.videoHeight
    );
    try {
      vm.__yspOrigGetUrls.call(vm, String(cfg.pid), String(cfg.vid), YSP_DEFN, 0);
    } catch (e) {
      console.log('initial downgrade failed ' + e);
    }

    var retried = false;
    var deadline = Date.now() + 6000;
    var timer = setInterval(function () {
      if (gen !== switchGen) {
        // 用户已经换台，交给换台的监视器
        clearInterval(timer);
        return;
      }
      var nv = document.querySelector('video');
      var ok =
        nv &&
        nv.readyState >= 2 &&
        !nv.paused &&
        nv.videoWidth > 0 &&
        (retried || nv.videoHeight <= 720);
      if (ok) {
        clearInterval(timer);
        console.log('downgrade ready ' + nv.videoWidth + 'x' + nv.videoHeight);
        revealOnFrame(gen, nv);
        return;
      }
      if (Date.now() > deadline) {
        if (!retried) {
          // 这个频道可能没有 shd，退回 fhd 恢复播放
          retried = true;
          deadline = Date.now() + 6000;
          console.log('downgrade timeout, retry fhd');
          try {
            vm.__yspOrigGetUrls.call(vm, String(cfg.pid), String(cfg.vid), 'fhd', 0);
          } catch (e) {
            console.log('downgrade retry failed ' + e);
          }
          return;
        }
        clearInterval(timer);
        console.log('downgrade give up');
        hideFreeze();
      }
    }, 60);
  }

  // 首次进入也要用目标档位：播放器的组件可能在页面加载后 1 秒内就取流，
  // 而下面的播放看门狗每秒才跑一次，会错过初始取流。这里每 250ms 试一次，
  // 打上补丁就停（最多试 30 秒）。
  var patchTries = 0;
  var patchTimer = setInterval(function () {
    patchTries++;
    if (patchQuality() || patchTries >= 120) clearInterval(patchTimer);
  }, 250);

  // 播放中途断流看门狗：每 3 秒巡检一次 currentTime，
  // 连续 12 秒无进展先原地重拉流，再过 12 秒仍无进展通知原生静默重载。
  function startPlaybackWatchdog() {
    if (window.__yspWatchdogStarted) return;
    window.__yspWatchdogStarted = true;
    var lastVideo = null;
    var lastTime = -1;
    var stallTicks = 0;
    var recoverStage = 0;

    setInterval(function () {
      // 页面切到后台、或正在换台/降档冻结期间，不计为卡顿
      if (document.hidden || freeze.style.display !== 'none') {
        stallTicks = 0;
        return;
      }
      var v = document.querySelector('video');
      if (v) {
        if (v !== lastVideo) {
          lastVideo = v;
          lastTime = v.currentTime;
          stallTicks = 0;
          recoverStage = 0;
          return;
        }
        var advancing =
          !v.paused &&
          !v.ended &&
          v.readyState >= 2 &&
          v.currentTime > lastTime + 0.05;
        if (advancing) {
          lastTime = v.currentTime;
          stallTicks = 0;
          recoverStage = 0;
          return;
        }
        // 如果只是被意外暂停，先尝试直接恢复播放
        if (v.paused || v.ended) {
          try {
            v.muted = false;
            var p = v.play();
            if (p && p.catch) p.catch(function () {});
          } catch (e) {}
        }
      }

      stallTicks++;
      console.log(
        'watchdog stall tick=' +
          stallTicks +
          ' stage=' +
          recoverStage +
          ' rs=' +
          (v ? v.readyState : -1) +
          ' t=' +
          (v ? Number(v.currentTime).toFixed(2) : '?')
      );

      // 第 1 级自愈（卡住约 12 秒）：尝试原地重拉当前频道流，不刷新整个页面
      if (stallTicks === 4 && recoverStage === 0) {
        recoverStage = 1;
        var vm = patchQuality();
        var cfg = vm && vm.videoConfig;
        if (vm && vm.__yspOrigGetUrls && cfg && cfg.pid && cfg.vid) {
          console.log('watchdog soft-recover pid=' + cfg.pid + ' defn=' + YSP_DEFN);
          try {
            vm.__yspOrigGetUrls.call(vm, String(cfg.pid), String(cfg.vid), YSP_DEFN, 0);
            return;
          } catch (e) {
            console.log('watchdog soft-recover failed ' + e);
          }
        }
        // 原地重拉条件不满足，直接进入第 2 级兜底重载
        stallTicks = 8;
      }

      // 第 2 级兜底（卡住约 24 秒）：通知原生层整页重载当前频道
      if (stallTicks >= 8) {
        stallTicks = 0;
        recoverStage = 0;
        console.log('watchdog notify stream lost');
        try {
          YspHost.onStreamLost();
        } catch (e) {}
      }
    }, 3000);
  }

  var tries = 0;
  var timer = setInterval(function () {
    tries++;
    var v = document.querySelector('video');
    if (v) {
      console.log(
        'video found at ' +
          tries +
          ' readyState=' +
          v.readyState +
          ' paused=' +
          v.paused +
          ' src=' +
          String(v.currentSrc || v.src).slice(0, 80)
      );
      if (v.paused || v.ended) {
        v.muted = false;
        var p = v.play();
        if (p && p.catch) {
          p.catch(function (e) {
            console.log('play rejected ' + e);
          });
        }
      }
      if (!v.paused && v.readyState >= 2) {
        console.log('playing ' + v.videoWidth + 'x' + v.videoHeight);
        patchQuality();
        try {
          YspHost.onPlaying();
        } catch (e) {}
        downgradeToShd(v);
        startPlaybackWatchdog();
        clearInterval(timer);
        return;
      }
    }
    if (tries >= 40) {
      console.log('give up, no playing video after ' + tries + 's');
      try {
        YspHost.onStalled('timeout');
      } catch (e) {}
      clearInterval(patchTimer);
      clearInterval(timer);
    }
  }, 1000);
})();
