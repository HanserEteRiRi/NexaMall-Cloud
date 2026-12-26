<script setup lang="ts">
defineProps<{ area: 'buyer' | 'merchant' | 'platform' }>()
</script>

<template>
  <svg viewBox="0 0 520 440" aria-hidden="true" xmlns="http://www.w3.org/2000/svg">
    <defs>
      <linearGradient id="nm-indigo" x2=".72" y2="1">
        <stop stop-color="#a7aeff"/>
        <stop offset=".26" stop-color="#817aff"/>
        <stop offset=".7" stop-color="#5147ec"/>
        <stop offset="1" stop-color="#3a2bce"/>
      </linearGradient>
      <linearGradient id="nm-side" x2=".9" y2=".4">
        <stop stop-color="#271b9f"/>
        <stop offset=".58" stop-color="#4433c8"/>
        <stop offset="1" stop-color="#6656f3"/>
      </linearGradient>
      <linearGradient id="nm-ice" x2=".2" y2="1">
        <stop stop-color="#fff"/>
        <stop offset=".55" stop-color="#f2f5ff"/>
        <stop offset="1" stop-color="#c3cbff"/>
      </linearGradient>
      <linearGradient id="nm-wall" x2=".25" y2="1">
        <stop stop-color="#7374e1"/>
        <stop offset="1" stop-color="#b1baff"/>
      </linearGradient>
      <linearGradient id="nm-sea" x2=".65" y2="1">
        <stop stop-color="#c4fff8"/>
        <stop offset=".45" stop-color="#56efcf"/>
        <stop offset="1" stop-color="#14bfae"/>
      </linearGradient>
      <linearGradient id="nm-sun" x2=".35" y2="1">
        <stop stop-color="#fff1a2"/>
        <stop offset=".35" stop-color="#ffce68"/>
        <stop offset="1" stop-color="#ff944c"/>
      </linearGradient>
      <radialGradient id="nm-ball" cx=".29" cy=".22" r=".8">
        <stop stop-color="#ffede1"/>
        <stop offset=".44" stop-color="#ff927a"/>
        <stop offset="1" stop-color="#f45467"/>
      </radialGradient>
      <radialGradient id="nm-shade">
        <stop stop-color="#4030ae" stop-opacity=".46"/>
        <stop offset="1" stop-color="#453ad2" stop-opacity="0"/>
      </radialGradient>
      <path id="nm-glint" d="M0-24Q3-3 21 0Q3 3 0 24Q-3 3-21 0Q-3-3 0-24"/>
      <g id="nm-box">
        <ellipse cx="7" cy="52" rx="100" ry="25" fill="url(#nm-shade)"/>
        <path d="M-73-31L9-9V60L-73 38Z" fill="url(#nm-sun)"/>
        <path d="M9-9L67-36V33L9 60Z" fill="#ee7739"/>
        <path d="M-73-31L-15-58L67-36L9-9Z" fill="#ffe49a"/>
        <path d="M-41-46L41-24V45L24 53V-16L-58-38Z" fill="#fff4d5"/>
        <path d="M-62 13L-40 19M-62 21L-49 24.5" fill="none" stroke="#bd592d" stroke-width="4"/>
      </g>
      <g id="nm-stripe">
        <path d="M0 0L31-57H66L35 0Z" fill="url(#nm-indigo)"/>
        <path d="M0-1H35V10A17.5 17.5 0 0 1 0 10Z" fill="url(#nm-side)"/>
        <path d="M35 0L66-57H101L70 0Z" fill="url(#nm-ice)"/>
        <path d="M35-1H70V10A17.5 17.5 0 0 1 35 10Z" fill="url(#nm-ice)"/>
      </g>
    </defs>

    <g fill="none" stroke="#9a99f6" stroke-width="1.4">
      <ellipse cx="260" cy="224" rx="247" ry="105" transform="rotate(-24 260 224)" opacity=".48"/>
      <path d="M78 290C-41 40 445 81 472 253Q482 318 404 341" stroke-dasharray="4 7" opacity=".58"/>
    </g>
    <circle cx="59" cy="164" r="11" fill="url(#nm-ball)"/>
    <circle cx="460" cy="246" r="6" fill="#8376ff"/>
    <use href="#nm-glint" transform="translate(420 71)" fill="url(#nm-sun)"/>
    <use href="#nm-glint" transform="translate(69 311) scale(.67)" fill="#7871ff"/>
    <use href="#nm-glint" transform="translate(93 71) scale(.48)" fill="#20cbb7"/>
    <ellipse cx="263" cy="360" rx="216" ry="49" fill="url(#nm-shade)"/>

    <g v-if="area === 'buyer'">
      <path d="M113 128L188 95L394 139L319 172Z" fill="url(#nm-side)"/>
      <path d="M113 128L188 95L185 145Z" fill="#22167f"/>
      <path d="M241 114V84C241 8 342 24 342 101V131" stroke="#4838c8" stroke-width="15" fill="none"/>
      <path d="M241 113V83C241 7 342 23 342 100V130" stroke="#9287ff" stroke-width="5" fill="none"/>
      <path d="M319 172L394 139L407 337L332 380Z" fill="url(#nm-side)"/>
      <path d="M357 156L407 337L332 380Z" fill="#2b1aae" opacity=".55"/>
      <path d="M113 128L319 172L332 380L100 331Z" fill="url(#nm-indigo)"/>
      <path d="M114 129L319 173L393 140M319 173L331 378" fill="none" stroke="#c9d2ff" stroke-width="2"/>
      <path d="M113 129L176 347L100 331Z" fill="#fff" opacity=".07"/>
      <g fill="#3926af" stroke="#abaeff" stroke-width="2">
        <circle cx="163" cy="169" r="11"/>
        <circle cx="264" cy="190" r="11"/>
      </g>
      <g fill="none" stroke-linecap="round">
        <path d="M166 172V129C166 46 267 67 267 149V193" stroke="#4130b0" stroke-opacity=".36" stroke-width="19"/>
        <path d="M163 169V126C163 43 264 64 264 146V190" stroke="url(#nm-ice)" stroke-width="15"/>
        <path d="M160 167V124C160 41 261 62 261 144V188" stroke="white" stroke-width="3"/>
      </g>
      <g transform="translate(208 266) skewY(12)" fill="url(#nm-ice)">
        <use href="#nm-glint" transform="scale(2.2)"/>
        <use href="#nm-glint" transform="translate(39 -39) scale(.76)"/>
      </g>
      <g transform="translate(363 330)">
        <ellipse cx="6" cy="57" rx="103" ry="23" fill="url(#nm-shade)"/>
        <path d="M-71-26L11-4V67L-71 45Z" fill="url(#nm-sea)"/>
        <path d="M11-4L72-32V39L11 67Z" fill="#109e9d"/>
        <path d="M-71-26L11-4L72-32V-6L11 22L-71 0Z" fill="#007f85" opacity=".42"/>
        <path d="M-76-37L10-14V11L-76-12Z" fill="url(#nm-sea)"/>
        <path d="M10-14L76-44V-19L10 11Z" fill="#1ab7a4"/>
        <path d="M-76-37L-10-67L76-44L10-14Z" fill="#a2ffeb"/>
        <path d="M-43-28L23-58L43-53L-23-23V58L-43 52Z" fill="url(#nm-ice)"/>
        <path d="M-52-48L-34-56L52-33V48L34 56V-25Z" fill="#fff"/>
        <path d="M34-25L52-33V48L34 56Z" fill="#ccdcf9"/>
        <path d="M0-40C-59-35-39-99 0-40C29-106 60-53 0-40Z" fill="none" stroke="url(#nm-sun)" stroke-width="12"/>
        <circle cy="-40" r="10" fill="url(#nm-sun)"/>
      </g>
    </g>
    <g v-else-if="area === 'merchant'">
      <path d="M97 315L337 363L421 325V341L337 379L97 331Z" fill="url(#nm-wall)"/>
      <path d="M97 315L181 277L421 325L337 363Z" fill="url(#nm-ice)"/>
      <path d="M105 147L337 193V355L105 309Z" fill="url(#nm-ice)"/>
      <path d="M337 193L413 159V321L337 355Z" fill="url(#nm-wall)"/>
      <g transform="translate(105 147) skewY(11.31)">
        <rect y="26" width="232" height="31" fill="#6963d1" opacity=".23"/>
        <rect x="19" y="48" width="110" height="82" rx="4" fill="url(#nm-side)"/>
        <path d="M26 55H124V125H26Z" fill="url(#nm-sea)"/>
        <path d="M26 112L66 55H92L43 125H26ZM54 125L103 55H113L64 125Z" fill="#fff" opacity=".38"/>
        <path d="M74 52V128" stroke="#5a51da" stroke-width="7"/>
        <rect x="12" y="126" width="124" height="10" rx="3" fill="url(#nm-indigo)"/>
        <rect x="150" y="48" width="65" height="114" rx="4" fill="url(#nm-side)"/>
        <rect x="157" y="54" width="53" height="108" fill="url(#nm-indigo)"/>
        <rect x="162" y="59" width="43" height="65" rx="2" fill="url(#nm-sea)"/>
        <path d="M162 100L191 59H205L162 120Z" fill="#fff" opacity=".38"/>
        <rect x="162" y="129" width="43" height="27" rx="2" fill="#4432d2"/>
        <rect x="158" y="108" width="6" height="17" rx="3" fill="url(#nm-sun)"/>
      </g>
      <path d="M113 72L154 54L434 110L393 128Z" fill="#c5caff"/>
      <path d="M113 72L393 128V154L113 98Z" fill="url(#nm-indigo)"/>
      <path d="M393 128L434 110V136L393 154L362 204L362 216L413 192V145L393 154Z" fill="url(#nm-side)"/>
      <path d="M362 204L393 154L413 145V181Z" fill="#4430bd"/>
      <g transform="translate(82 148) skewY(11.31)">
        <use href="#nm-stripe"/>
        <use href="#nm-stripe" x="70"/>
        <use href="#nm-stripe" x="140"/>
        <use href="#nm-stripe" x="210"/>
        <path d="M0 0H280M31-57H311" stroke="#fff" opacity=".5" stroke-width="2"/>
      </g>
      <g transform="translate(252 111) skewY(11.31)">
        <rect x="-40" y="-41" width="80" height="60" rx="18" fill="#4031b1"/>
        <rect x="-43" y="-45" width="80" height="60" rx="18" fill="url(#nm-ice)"/>
        <use href="#nm-glint" transform="translate(-3 -15) scale(.96)" fill="url(#nm-indigo)"/>
      </g>
      <use href="#nm-box" transform="translate(392 317) scale(.87)"/>
      <use href="#nm-box" transform="translate(335 359) scale(.62)"/>
    </g>

    <g v-else>
      <path d="M100 328H420V351A160 42 0 0 1 100 351Z" fill="url(#nm-side)"/>
      <ellipse cx="260" cy="328" rx="160" ry="42" fill="url(#nm-ice)" stroke="white" stroke-width="2"/>
      <ellipse cx="260" cy="327" rx="136" ry="32" fill="url(#nm-indigo)"/>
      <ellipse cx="260" cy="331" rx="123" ry="27" fill="#3224aa"/>
      <ellipse cx="260" cy="331" rx="103" ry="20" stroke="#56efcf" stroke-width="3" fill="none"/>
      <ellipse cx="260" cy="331" rx="91" ry="19" fill="url(#nm-shade)"/>
      <path d="M244 45L271 41Q333 83 397 89V151Q397 254 269 315L242 319Z" fill="url(#nm-side)"/>
      <path d="M244 45L271 41Q333 83 397 89L370 94Q306 87 244 45Z" fill="#bbbaff"/>
      <path d="M244 45Q306 87 370 94V156Q370 259 244 319Q118 259 118 156V94Q182 87 244 45Z"
            fill="url(#nm-indigo)" stroke="#c4cbff" stroke-width="3"/>
      <path d="M244 68Q298 102 349 111V156Q349 244 244 295Q139 244 139 156V111Q190 102 244 68Z"
            fill="url(#nm-side)" stroke="#b2bbff" stroke-width="2"/>
      <path d="M244 75Q297 108 344 115V156Q344 240 244 289Q144 240 144 156V115Q191 108 244 75Z"
            fill="url(#nm-indigo)"/>
      <path d="M244 75Q191 108 144 115V156Q144 240 244 289Z" fill="#fff" opacity=".12"/>
      <g fill="none" stroke-linecap="round" stroke-linejoin="round" stroke-width="24">
        <path d="M196 184L230 218L299 144" stroke="#3122b8" opacity=".63"/>
        <path d="M194 177L228 211L297 137" stroke="url(#nm-ice)"/>
      </g>
      <g transform="translate(379 257) rotate(12)">
        <rect x="-20" y="-44" width="40" height="51" rx="20" stroke="url(#nm-ice)" stroke-width="11" fill="none"/>
        <rect x="-32" y="-11" width="74" height="59" rx="14" fill="#149f99"/>
        <rect x="-37" y="-11" width="72" height="59" rx="14" fill="url(#nm-sea)"/>
        <circle cy="13" r="8" fill="#322688"/>
        <path d="M0 14V28" stroke="#322688" stroke-width="8" stroke-linecap="round"/>
      </g>
    </g>
  </svg>
</template>
