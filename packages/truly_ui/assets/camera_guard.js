// The camera's guard on every Truly web app (the user asked, 2026-11-01: a
// laptop's webcam stayed on after the camera screen was gone; "whenever one
// of our web apps activates the webcam we need a permanent snack bar that
// gives the user the ability to close the webcam"). Loaded by each web
// app's index.html before Flutter starts. It keeps every camera stream any
// part of the app opens (navigator.mediaDevices.getUserMedia), and while
// one is live shows a bar at the top, outside Flutter, that stays until the
// camera is off: "Your camera is on" and Turn off camera, which stops them
// all at once, whichever screen forgot to.
(function () {
  if (window.__trulyCameraGuard) return;
  window.__trulyCameraGuard = true;
  var media = navigator.mediaDevices;
  if (!media || !media.getUserMedia) return;

  var streams = new Set();
  var ask = media.getUserMedia.bind(media);
  media.getUserMedia = function (constraints) {
    return ask(constraints).then(function (stream) {
      if (stream.getVideoTracks().length > 0) {
        streams.add(stream);
        stream.getTracks().forEach(function (t) {
          t.addEventListener('ended', update);
        });
        update();
      }
      return stream;
    });
  };

  function live() {
    var on = false;
    streams.forEach(function (s) {
      var any = s.getVideoTracks().some(function (t) { return t.readyState === 'live'; });
      if (any) on = true; else streams.delete(s);
    });
    return on;
  }

  function stopAll() {
    streams.forEach(function (s) {
      s.getTracks().forEach(function (t) { t.stop(); });
    });
    streams.clear();
    update();
  }

  var bar = null;
  function show() {
    bar = document.createElement('div');
    bar.setAttribute('role', 'status');
    bar.style.cssText =
      'position:fixed;top:8px;left:50%;transform:translateX(-50%);z-index:2147483647;' +
      'display:flex;align-items:center;gap:12px;padding:8px 8px 8px 14px;' +
      'background:#1d1b20;color:#fff;border-radius:22px;box-shadow:0 4px 14px rgba(0,0,0,.35);' +
      'font:600 14px system-ui,"Segoe UI",sans-serif;max-width:calc(100vw - 32px)';
    var dot = document.createElement('span');
    dot.style.cssText = 'width:10px;height:10px;border-radius:50%;background:#ff3b30;flex:none';
    var words = document.createElement('span');
    words.textContent = 'Your camera is on';
    var off = document.createElement('button');
    off.type = 'button';
    off.textContent = 'Turn off camera';
    off.style.cssText =
      'border:0;border-radius:16px;padding:6px 12px;background:#F53CEC;color:#fff;' +
      'font:700 13px system-ui,"Segoe UI",sans-serif;cursor:pointer';
    off.addEventListener('click', stopAll);
    bar.appendChild(dot);
    bar.appendChild(words);
    bar.appendChild(off);
    document.body.appendChild(bar);
  }

  function update() {
    var on = live();
    if (on && !bar && document.body) show();
    else if (!on && bar) { bar.remove(); bar = null; }
  }

  // A stopped track says nothing: looked at every second too.
  setInterval(update, 1000);
})();
