import JSZip from 'jszip'

const drawing = 'http://schemas.openxmlformats.org/drawingml/2006'
const office = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const declaration = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
const escape = (s: string) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')

interface Series {
  labels: string[]
  values: number[]
  labelsRef: string
  valuesRef: string
}

function points(items: (string | number)[]) {
  return (
    '<c:ptCount val="' +
    items.length +
    '"/>' +
    items.map((v, i) => `<c:pt idx="${i}"><c:v>${escape(String(v))}</c:v></c:pt>`).join('')
  )
}

function chart(s: Series, bar: boolean) {
  const color = (hex: string) => `<a:solidFill><a:srgbClr val="${hex}"/></a:solidFill>`
  const seriesStyle = bar
    ? `<c:spPr>${color('13826C')}</c:spPr><c:invertIfNegative val="0"/>` +
      s.values
        .map((v, i) => (v < 0 ? `<c:dPt><c:idx val="${i}"/><c:spPr>${color('C45639')}</c:spPr></c:dPt>` : ''))
        .join('')
    : `<c:spPr><a:ln w="28575">${color('116C59')}</a:ln></c:spPr><c:marker><c:symbol val="circle"/><c:size val="6"/><c:spPr>${color('116C59')}</c:spPr></c:marker>`
  const kind = bar ? 'barChart' : 'lineChart'
  const labels =
    s.values.length <= 8
      ? `<c:dLbls><c:numFmt formatCode="#,##0.00##" sourceLinked="0"/><c:dLblPos val="${bar ? 'outEnd' : 't'}"/><c:showVal val="1"/></c:dLbls>`
      : ''
  return (
    declaration +
    `<c:chartSpace xmlns:c="${drawing}/chart" xmlns:a="${drawing}/main">
 <c:chart><c:autoTitleDeleted val="1"/><c:plotArea><c:layout/>
 <c:${kind}>${bar ? '<c:barDir val="bar"/>' : ''}<c:grouping val="${bar ? 'clustered' : 'standard'}"/>
 <c:ser><c:idx val="0"/><c:order val="0"/>${seriesStyle}
 <c:cat><c:strRef><c:f>${s.labelsRef}</c:f><c:strCache>${points(s.labels)}</c:strCache></c:strRef></c:cat>
 <c:val><c:numRef><c:f>${s.valuesRef}</c:f><c:numCache><c:formatCode>General</c:formatCode>${points(s.values)}</c:numCache></c:numRef></c:val>
 </c:ser>${labels}${bar ? '<c:gapWidth val="90"/>' : '<c:smooth val="0"/>'}
 <c:axId val="1"/><c:axId val="2"/></c:${kind}>
 <c:catAx><c:axId val="1"/><c:scaling><c:orientation val="${bar ? 'maxMin' : 'minMax'}"/></c:scaling>
 <c:axPos val="${bar ? 'l' : 'b'}"/><c:tickLblPos val="low"/><c:crossAx val="2"/><c:crosses val="autoZero"/></c:catAx>
 <c:valAx><c:axId val="2"/><c:scaling><c:orientation val="minMax"/></c:scaling><c:axPos val="${bar ? 'b' : 'l'}"/>
 ${bar ? '' : '<c:majorGridlines><c:spPr><a:ln>' + color('EDF1F1') + '</a:ln></c:spPr></c:majorGridlines>'}
 <c:numFmt formatCode="General" sourceLinked="0"/><c:tickLblPos val="low"/><c:crossAx val="1"/><c:crosses val="${bar ? 'max' : 'autoZero'}"/><c:crossBetween val="between"/></c:valAx>
 </c:plotArea></c:chart><c:spPr><a:ln><a:noFill/></a:ln></c:spPr></c:chartSpace>`
  )
}

function anchor(id: number, col: number) {
  const point = (x: number, y: number) =>
    `<xdr:col>${x}</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>${y}</xdr:row><xdr:rowOff>0</xdr:rowOff>`
  return `<xdr:twoCellAnchor><xdr:from>${point(col, 6)}</xdr:from><xdr:to>${point(col + 2, 18)}</xdr:to>
 <xdr:graphicFrame macro=""><xdr:nvGraphicFramePr><xdr:cNvPr id="${id + 1}" name="Chart ${id}"/><xdr:cNvGraphicFramePr/></xdr:nvGraphicFramePr>
 <xdr:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/></xdr:xfrm>
 <a:graphic><a:graphicData uri="${drawing}/chart"><c:chart xmlns:c="${drawing}/chart" xmlns:r="${office}" r:id="rId${id}"/></a:graphicData></a:graphic>
 </xdr:graphicFrame><xdr:clientData/></xdr:twoCellAnchor>`
}

// ExcelJS writes the cells but has no native chart writer. This fresh summary
// sheet has no existing drawings, links or relationships.
export async function addReportCharts(bytes: ArrayBuffer, channels: Series, trend: Series) {
  const zip = await JSZip.loadAsync(bytes)
  const rels = (type: string, targets: string[]) =>
    declaration +
    '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">' +
    targets
      .map((target, i) => `<Relationship Id="rId${i + 1}" Type="${office}/${type}" Target="${target}"/>`)
      .join('') +
    '</Relationships>'
  const sheet = 'xl/worksheets/sheet1.xml'
  const xml = await zip.file(sheet)!.async('string')
  zip.file(sheet, xml.replace('</worksheet>', `<drawing xmlns:r="${office}" r:id="rId1"/></worksheet>`))
  zip.file('xl/worksheets/_rels/sheet1.xml.rels', rels('drawing', ['../drawings/drawing1.xml']))
  zip.file(
    'xl/drawings/drawing1.xml',
    declaration +
      `<xdr:wsDr xmlns:xdr="${drawing}/spreadsheetDrawing" xmlns:a="${drawing}/main">${anchor(1, 0)}${anchor(2, 2)}</xdr:wsDr>`,
  )
  zip.file(
    'xl/drawings/_rels/drawing1.xml.rels',
    rels('chart', ['../charts/chart1.xml', '../charts/chart2.xml']),
  )
  zip.file('xl/charts/chart1.xml', chart(channels, true))
  zip.file('xl/charts/chart2.xml', chart(trend, false))
  const types = await zip.file('[Content_Types].xml')!.async('string')
  const parts = ['drawings/drawing1', 'charts/chart1', 'charts/chart2'].map(
    (path, i) =>
      `<Override PartName="/xl/${path}.xml" ContentType="application/vnd.openxmlformats-officedocument.drawing${i ? 'ml.chart' : ''}+xml"/>`,
  )
  zip.file('[Content_Types].xml', types.replace('</Types>', parts.join('') + '</Types>'))
  return zip.generateAsync({ type: 'arraybuffer', compression: 'DEFLATE' })
}
