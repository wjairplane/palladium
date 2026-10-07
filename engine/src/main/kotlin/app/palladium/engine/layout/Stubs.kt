package app.palladium.engine.layout

internal fun LayoutEngine.layoutFlex(box: BlockBox, contentW: Double, fixedContentH: Double?): Double = 0.0
internal fun LayoutEngine.flexIntrinsic(box: BlockBox, min: Boolean): Double = 0.0
internal fun LayoutEngine.layoutGrid(box: BlockBox, contentW: Double, fixedContentH: Double?): Double = 0.0
internal fun LayoutEngine.gridIntrinsic(box: BlockBox, min: Boolean): Double = 0.0
internal fun LayoutEngine.layoutTableBox(box: BlockBox, cbW: Double, bfc: FloatCtx, pBfcX: Double, pBfcY: Double, fixedW: Double?) {}
internal fun LayoutEngine.tableIntrinsic(box: BlockBox, min: Boolean): Double = 0.0
