import QtQuick
import Quickshell
import qs.Commons
import qs.Commons as Commons
import qs.Ui
import "omakit"

BarWidget {
  id: root
  moduleName: "io.github.ekollof.questhead"

  // One status object, read from a helper script. Nothing runs while the
  // popup is closed except a slow refresh that keeps the bar icon honest.
  property var status: null
  property bool popupOpen: false
  property string errorText: ""

  readonly property bool running: status ? status.active === true : false
  readonly property int clients: status ? Number(status.clients) : 0
  readonly property string screenName: status && status.output ? status.output : ""

  // Headset-view preview: latest streamed frame as a server-decoded PNG
  property string snapshotPath: ""
  property int snapshotTick: 0
  property int snapshotW: 480
  property int snapshotH: 270
  property string snapshotOutput: ""
  /** Pinned preview output ("" = freshest session). */
  property string snapshotFor: ""

  // md-cast_connected / md-cast_off
  readonly property string glyph: running ? "\u{F0119}" : "\u{F078A}"

  implicitWidth: button.implicitWidth
  implicitHeight: button.implicitHeight

  Commons.Translations { id: strings; directory: Qt.resolvedUrl("i18n") }

  readonly property string helper: decodeURIComponent(
    Qt.resolvedUrl("bin/questhead-ctl").toString().replace(/^file:\/\//, ""))

  // omakit's Run starts the program with a closed environment (PATH, HOME,
  // LANG, XDG_RUNTIME_DIR). hyprctl also needs the compositor signature and
  // the session bus, so forward just those.
  readonly property var childEnv: {
    var e = {}
    var pairs = [
      ["HYPRLAND_INSTANCE_SIGNATURE", "HYPRLAND_INSTANCE_SIGNATURE"],
      ["WAYLAND_DISPLAY", "WAYLAND_DISPLAY"],
      ["DBUS_SESSION_BUS_ADDRESS", "DBUS_SESSION_BUS_ADDRESS"]
    ]
    for (var i = 0; i < pairs.length; i++) {
      var v = Quickshell.env(pairs[i][0])
      if (v !== undefined && v !== null && String(v) !== "") e[pairs[i][1]] = String(v)
    }
    return e
  }

  Component.onCompleted: refresh()

  // Bar icon only needs a coarse view; the popup refreshes while visible.
  Timer {
    interval: 15000
    running: !root.popupOpen
    repeat: true
    onTriggered: root.refresh()
  }

  Timer {
    interval: 2000
    running: root.popupOpen
    repeat: true
    onTriggered: root.refresh()
  }

  // While the popup is up and a panel is connected, keep the preview fresh.
  Timer {
    interval: 1500
    running: root.popupOpen && root.clients > 0
    repeat: true
    onTriggered: root.requestSnapshot(root.snapshotFor)
  }

  function refresh() {
    if (statusRun.running) return
    statusRun.start()
  }

  function requestSnapshot(forOutput) {
    if (forOutput !== undefined) root.snapshotFor = String(forOutput || "")
    if (snapshotRun.running) return
    var cmd = root.helper === "" ? [] : [root.helper, "snapshot"]
    if (root.snapshotFor !== "") cmd.push(root.snapshotFor)
    snapshotRun.command = cmd
    snapshotRun.start()
  }

  function runAction(action, arg1, arg2) {
    if (actionRun.running) return
    var cmd = root.helper === "" ? [] : [root.helper, action]
    if (arg1 !== undefined) cmd.push(String(arg1))
    if (arg2 !== undefined) cmd.push(String(arg2))
    errorText = ""
    actionRun.command = cmd
    actionRun.start()
  }

  function applyStatus(result) {
    if (result.state !== "ok") {
      var detail = result.state
      if (result.reason) detail += " · " + result.reason
      if (result.stderr) detail += " · " + String(result.stderr).split("\n")[0]
      errorText = strings.t("error") + " (" + detail + ")"
      return
    }
    try {
      var parsed = JSON.parse(result.stdout)
      if (parsed && parsed.error) {
        errorText = strings.t("error") + ": " + String(parsed.error)
        return
      }
      status = parsed
      errorText = ""
    } catch (e) {
      errorText = strings.t("error") + " (bad status JSON)"
    }
  }

  Run {
    id: statusRun
    command: root.helper === "" ? [] : [root.helper, "status"]
    environment: root.childEnv
    deadlineMs: 5000
    onFinished: result => root.applyStatus(result)
  }

  Run {
    id: actionRun
    command: []
    environment: root.childEnv
    deadlineMs: 30000
    onFinished: result => {
      root.applyStatus(result)
      if (result.state === "ok") root.refresh()
    }
  }

  Run {
    id: snapshotRun
    command: root.helper === "" ? [] : [root.helper, "snapshot"]
    environment: root.childEnv
    deadlineMs: 5000
    onFinished: result => {
      if (result.state !== "ok") return
      try {
        var parsed = JSON.parse(result.stdout)
        if (parsed && parsed.ok && parsed.path) {
          root.snapshotPath = String(parsed.path)
          root.snapshotW = Number(parsed.width) || 480
          root.snapshotH = Number(parsed.height) || 270
          root.snapshotOutput = String(parsed.output || "")
          root.snapshotTick++
        } else if (parsed && parsed.error && root.snapshotFor !== "") {
          // Pinned panel went away: fall back to freshest next tick.
          root.snapshotFor = ""
        }
      } catch (e) { /* keep the last good frame */ }
    }
  }

  WidgetButton {
    id: button
    anchors.fill: parent
    bar: root.bar
    text: root.glyph
    tooltipText: root.running
      ? strings.t("tooltip.running").arg(Commons.I18n.formatNumber(root.clients))
      : strings.t("tooltip.stopped")
    active: root.running
    onPressed: function(mouseButton) {
      if (mouseButton === Qt.RightButton) {
        root.runAction(root.running ? "stop" : "start")
        return
      }
      root.popupOpen = !root.popupOpen
      if (root.popupOpen) { root.refresh(); root.requestSnapshot() }
    }
  }

  function close() { popupOpen = false }

  PopupCard {
    id: popup
    anchorItem: root
    bar: root.bar
    owner: root
    open: root.popupOpen
    contentWidth: popup.fittedContentWidth(Style.space(320))
    contentHeight: popup.fittedContentHeight(column.implicitHeight)

    Column {
      id: column
      width: parent.width
      spacing: Style.space(10)

      // ---- header ----
      Row {
        width: parent.width
        spacing: Style.space(8)

        Text {
          textFormat: Text.PlainText
          text: strings.t("title")
          color: Commons.Color.popups.text
          font.family: Style.font.family
          font.pixelSize: Style.font.subtitle
          font.bold: true
        }

        Item { width: parent.width - 200; height: 1 }

        Text {
          textFormat: Text.PlainText
          text: root.running ? strings.t("status.running") : strings.t("status.stopped")
          color: root.running ? Commons.Color.popups.text
                              : Util.alpha(Commons.Color.popups.text, 0.55)
          font.family: Style.font.family
          font.pixelSize: Style.font.body
        }
      }

      Text {
        width: parent.width
        textFormat: Text.PlainText
        wrapMode: Text.WordWrap
        text: root.errorText !== ""
          ? root.errorText
          : strings.t("status.screen") + ": " + (root.screenName === "" ? strings.t("status.none") : root.screenName)
            + (root.status && root.status.mode ? "  " + root.status.mode : "")
        color: root.errorText !== "" ? Commons.Color.urgent
                                     : Util.alpha(Commons.Color.popups.text, 0.55)
        font.family: Style.font.family
        font.pixelSize: Style.font.caption
      }

      // ---- headset view (latest frame, server-decoded) ----
      Column {
        width: parent.width
        spacing: Style.space(6)
        visible: root.clients > 0

        Text {
          textFormat: Text.PlainText
          text: strings.t("preview.title") + (root.snapshotOutput !== "" ? " — " + root.snapshotOutput : "")
          color: Util.alpha(Commons.Color.popups.text, 0.55)
          font.family: Style.font.family
          font.pixelSize: Style.font.caption
        }

        Row {
          width: parent.width
          spacing: Style.space(6)
          visible: root.status && root.status.outputs && root.status.outputs.length > 1

          Repeater {
            model: root.status && root.status.outputs ? root.status.outputs : []
            Button {
              text: String(modelData)
              active: root.snapshotOutput === String(modelData)
              onClicked: root.requestSnapshot(String(modelData))
            }
          }
        }

        Rectangle {
          width: parent.width
          height: width * (root.snapshotW > 0 ? root.snapshotH / root.snapshotW : 9 / 16)
          radius: Style.space(4)
          color: Util.alpha(Commons.Color.popups.text, 0.08)
          clip: true

          Image {
            anchors.fill: parent
            fillMode: Image.PreserveAspectCrop
            asynchronous: true
            source: root.snapshotPath !== "" ? "file://" + root.snapshotPath + "?v=" + root.snapshotTick : ""
          }

          Text {
            anchors.centerIn: parent
            visible: root.snapshotPath === ""
            textFormat: Text.PlainText
            text: strings.t("preview.waiting")
            color: Util.alpha(Commons.Color.popups.text, 0.55)
            font.family: Style.font.family
            font.pixelSize: Style.font.caption
          }
        }

        Button {
          text: strings.t("preview.monitor")
          onClicked: root.runAction("monitor", root.snapshotFor)
        }
      }

      // ---- server ----
      Row {
        width: parent.width
        spacing: Style.space(6)

        Button {
          text: root.running ? strings.t("action.stop") : strings.t("action.start")
          onClicked: root.runAction(root.running ? "stop" : "start")
        }
        Button {
          text: strings.t("action.restart")
          enabled: root.running
          onClicked: root.runAction("restart")
        }
      }

      // ---- virtual screens ----
      Text {
        textFormat: Text.PlainText
        text: strings.t("screens.title")
        color: Util.alpha(Commons.Color.popups.text, 0.55)
        font.family: Style.font.family
        font.pixelSize: Style.font.caption
      }

      Row {
        width: parent.width
        spacing: Style.space(6)

        Button {
          text: strings.t("screens.on")
          onClicked: root.runAction("screen", "on", "1920x1080@60")
        }
        Button {
          text: strings.t("screens.wide")
          onClicked: root.runAction("screen", "on", "2560x1080@60")
        }
        Button {
          text: strings.t("screens.off")
          onClicked: root.runAction("screen", "off")
        }
      }

      // ---- tunables ----
      Text {
        textFormat: Text.PlainText
        text: strings.t("tuning.title")
        color: Util.alpha(Commons.Color.popups.text, 0.55)
        font.family: Style.font.family
        font.pixelSize: Style.font.caption
      }

      Grid {
        width: parent.width
        columns: 2
        rowSpacing: Style.space(6)
        columnSpacing: Style.space(10)

        Text {
          textFormat: Text.PlainText
          text: strings.t("tuning.fps")
          color: Util.alpha(Commons.Color.popups.text, 0.55)
          font.family: Style.font.family
          font.pixelSize: Style.font.caption
        }
        Row {
          spacing: Style.space(4)
          Repeater {
            model: [30, 60]
            Button {
              text: String(modelData)
              active: root.status && Number(root.status.fps) === modelData
              onClicked: root.runAction("set", "QH_FPS", modelData)
            }
          }
        }

        Text {
          textFormat: Text.PlainText
          text: strings.t("tuning.bitrate")
          color: Util.alpha(Commons.Color.popups.text, 0.55)
          font.family: Style.font.family
          font.pixelSize: Style.font.caption
        }
        Row {
          spacing: Style.space(4)
          Repeater {
            model: [10, 20, 30]
            Button {
              text: String(modelData)
              active: root.status && Number(root.status.bitrate) === modelData
              onClicked: root.runAction("set", "QH_BITRATE", modelData)
            }
          }
        }

        Text {
          textFormat: Text.PlainText
          text: strings.t("tuning.codec")
          color: Util.alpha(Commons.Color.popups.text, 0.55)
          font.family: Style.font.family
          font.pixelSize: Style.font.caption
        }
        Row {
          spacing: Style.space(4)
          Repeater {
            model: ["auto", "h264", "hevc"]
            Button {
              text: modelData
              active: root.status && String(root.status.codec) === modelData
              onClicked: root.runAction("set", "QH_CODEC", modelData)
            }
          }
        }

        Text {
          textFormat: Text.PlainText
          text: strings.t("tuning.encoder")
          color: Util.alpha(Commons.Color.popups.text, 0.55)
          font.family: Style.font.family
          font.pixelSize: Style.font.caption
        }
        Row {
          spacing: Style.space(4)
          Repeater {
            model: ["auto", "vaapi", "x264"]
            Button {
              text: modelData
              active: root.status && String(root.status.encoder) === modelData
              onClicked: root.runAction("set", "QH_ENCODER", modelData)
            }
          }
        }
      }
    }
  }
}
