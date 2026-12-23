package com.maxyuan.outlookcalsync

/** Reader chrome follows the app theme; the HTML paper can independently stay white at night. */
internal object MailReaderStyle {
    fun css(night: Boolean, darkPaper: Boolean) = with(MailColors(night)) {
        val htmlBg = if (darkPaper) paper else "#FFFFFF"
        val htmlFg = if (darkPaper) "#E5E7EB" else "#152238"
        val link = if (darkPaper) accent else "#175AD4"
        """
            * { box-sizing:border-box }
            html,body { margin:0; padding:0; background:$paper; color:$ink; font:16px/1.55 Roboto, sans-serif }
            .conv-stream { max-width:760px; margin:auto; padding-bottom:24px; overflow-wrap:anywhere }
            .thread-head { padding:22px 20px 18px; border-bottom:1px solid $rule }
            .thread-subject { margin:0; font-size:24px; font-weight:700; line-height:1.32; letter-spacing:-.35px }
            .thread-meta { display:flex; flex-wrap:wrap; align-items:center; gap:6px; margin-top:12px }
            .thread-meta:empty { display:none }
            .pill,.mini-tag { display:inline-block; max-width:100%; padding:3px 9px; border-radius:7px;
                font-size:12px; line-height:1.5; font-weight:500; background:$wash; color:$secondary }
            .mini-tag { padding:1px 6px; font-size:11px; max-width:40%; flex:none }
            .pill-sent,.mini-tag-sent { color:$accent; background:$selectedBg }
            .pill-important { color:$danger }
            .msg-row { border-bottom:1px solid $rule }
            .msg-summary,.mid-stack-bar,.meta-fold>summary,.quote-fold>.dots-btn {
                cursor:pointer; list-style:none; -webkit-tap-highlight-color:transparent }
            .msg-summary::-webkit-details-marker,.mid-stack-bar::-webkit-details-marker,
            .meta-fold>summary::-webkit-details-marker,.quote-fold>.dots-btn::-webkit-details-marker { display:none }
            .msg-summary,.mid-stack-bar { display:flex; align-items:center; gap:12px; padding:16px 20px }
            .msg-summary:active,.mid-stack-bar:active,.att-chip:active { background:$selectedBg }
            .avatar,.stack-count { width:40px; height:40px; display:flex; align-items:center; justify-content:center;
                border-radius:50%; font-size:15px; font-weight:700; flex:none; overflow:hidden }
            .sum-main,.stack-text { flex:1; min-width:0 }
            .sum-top,.sender-wrap { display:flex; align-items:center; gap:7px; min-width:0 }
            .sum-top { justify-content:space-between }
            .sender,.mini-tag,.snippet,.stack-sub,.file-name { white-space:nowrap; overflow:hidden; text-overflow:ellipsis }
            .sender { font-size:16px; font-weight:600 }
            .time { color:$muted; font-size:12px; flex:none; font-variant-numeric:tabular-nums }
            .snippet { font-size:14px; color:$secondary; margin-top:2px }
            .msg-row[open]>.msg-summary { padding-bottom:0; align-items:flex-start }
            .msg-row[open]>.msg-summary .snippet,.msg-row[open]>.msg-summary .has-files { display:none }
            .meta-wrap { margin:-16px 20px 12px 72px }
            .meta-fold>summary { color:$secondary; font-size:13px; min-height:30px; padding:1px 0 7px }
            .meta-caret,.stack-cue::after { display:inline-block; margin:0 2px 3px 8px; width:6px; height:6px;
                border:solid $accent; border-width:0 1.5px 1.5px 0; transform:rotate(45deg) }
            .stack-cue::after { content:"" }
            .meta-fold[open] .meta-caret,.stack-open-label.stack-cue::after { transform:rotate(225deg); margin-bottom:0 }
            .meta-table { margin-left:-52px; background:$wash; color:$secondary; border-radius:12px;
                padding:12px 14px; font-size:13px; line-height:1.85 }
            .meta-table b { color:$ink; font-weight:500 }
            .att-strip { display:flex; flex-wrap:wrap; gap:8px; padding:0 20px 16px }
            .att-chip { display:flex; align-items:center; gap:10px; border:1px solid $rule; border-radius:13px;
                padding:10px 12px; text-decoration:none; color:$ink; flex:1 1 245px; min-width:0; max-width:100% }
            .file-type { color:$accent; background:$selectedBg; font-weight:bold; font-size:11px; min-width:38px;
                padding:10px 4px; border-radius:8px; text-align:center; flex:none }
            .file-body { display:flex; flex-direction:column; flex:1; min-width:0 }
            .file-name { font-size:14px; font-weight:500 }
            .file-size,.loading-note { color:$muted; font-size:12px }
            .download { color:$accent; flex:none }
            .html-surface,.plain-surface { padding:4px 20px 14px; font-size:16px; line-height:1.66;
                max-width:100%; overflow-x:auto; overflow-wrap:break-word }
            .plain-surface { white-space:pre-wrap }
            .html-surface { background:$htmlBg; color:$htmlFg }
            .html-surface img { max-width:100% !important; height:auto !important }
            .html-surface table { max-width:100% !important }
            .html-surface pre,.html-surface code { white-space:pre-wrap !important; word-break:break-word !important }
            .html-surface a { color:$link; word-break:break-word }
            .plain-surface a { color:$accent; word-break:break-word }
            .html-surface.dark-body hr { border:0; border-top:1px solid $rule }
            .html-surface.dark-body table,.html-surface.dark-body td,.html-surface.dark-body th { border-color:$rule !important }
            .loading-note { margin-top:8px }
            .quote-fold { margin:8px 0 }
            .quote-fold>.dots-btn { display:inline-block; background:$wash; color:$secondary; border-radius:10px;
                padding:6px 14px; font-size:15px; letter-spacing:2px; line-height:28px }
            .quote-body { font-size:14px; border-left:3px solid $rule; padding-left:12px; margin:10px 0 }
            .msg-foot { padding:0 20px 8px }
            .foot-link { display:inline-flex; align-items:center; min-height:40px; font-size:13px; color:$accent; text-decoration:none }
            .mid-stack-bar { background:$wash; border-bottom:1px solid $rule }
            .stack-count { background:$paper; color:$accent }
            .stack-title { font-size:14px; font-weight:600 }
            .stack-sub { color:$secondary; font-size:12px; margin-top:3px }
            .stack-cue { color:$accent; font-size:13px; flex:none }
            .mid-stack[open] .stack-closed-label,.mid-stack:not([open]) .stack-open-label,.mid-stack[open] .stack-sub { display:none }
            @media (max-width:360px) {
                .thread-subject { font-size:21px }
                .msg-summary,.mid-stack-bar { padding-left:14px; padding-right:14px; gap:9px }
                .meta-wrap { margin-left:63px }
                .meta-table { margin-left:-49px }
                .thread-head,.att-strip,.html-surface,.plain-surface,.msg-foot { padding-left:14px; padding-right:14px }
            }
        """.trimIndent()
    }
}
