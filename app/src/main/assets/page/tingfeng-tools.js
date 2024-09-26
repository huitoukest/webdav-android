/**
* 通过公共池数据+超时时间+循环遍历转异步为同步
* step: 1. run js metod
* 2.submit Long thirdTask with methodName
* 3.wait callback
*/
var commonEventPool = {
}

function addToEventPool(flag,callbackF){
	commonEventPool['' + flag] = callbackF;
}

/**
* 第三方调用通过flag调用函数,最多支持7个参数
* @param flag 回调的函数标识符,因为回调的可能是匿名函数,所以这里以flag来定位
* @param p1-p7 回调的函数对应的参数
*/
function callByFlag(flag,p1,p2,p3,p,p5,p6,p7){
	try{
		commonEventPool['' + flag](p1,p2,p3,p,p5,p6,p7);
	}finally{
		delete commonEventPool['' + flag]; 
	}
}

function insert(arr, index, element) {
  arr.splice(index, 0, element);
}
/**
* 提交一个任务,通过回调得到结果
* @param funName 调用的函数名称
* @param params 调用的函数参数,数组,不存在时使用空数组
* @param callbackF 回调的函数
*/
function submit(funName,params,callbackF){
	var timestamp = new Date().getTime();
	var flag = funName.replace(/\s|\./g,"_") + "_" + timestamp;
	insert(params,0,flag);
	try{
		addToEventPool(flag,callbackF);
		eval(funName + '').apply(this,params);
	}catch(e){
		console.error(e);
	}
}