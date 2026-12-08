$version: "2"

namespace com.dwolla.alarmcleanup

use smithy4s.meta#only

apply com.amazonaws.cloudwatch#DescribeAlarms @only
apply com.amazonaws.cloudwatch#SetAlarmState @only
apply com.amazonaws.cloudwatch#DeleteAlarms @only
apply com.amazonaws.ec2#DescribeInstances @only
